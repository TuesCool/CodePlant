package com.codeplant.portal.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.codeplant.portal.engine.NativeAgentRuntime
import com.codeplant.portal.wechat.Contact
import com.codeplant.portal.wechat.Outcome
import com.codeplant.portal.wechat.WeChatDiagnostics
import com.codeplant.portal.wechat.WeChatResolver
import com.codeplant.portal.wechat.WxPageClassifier
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedNotification(
    val packageName: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("title", title)
        put("text", text)
        put("postTimeMs", postTimeMs)
    }
}

data class WeChatDirectReplyHandle(
    val sbnKey: String,
    val chatName: String,
    val pendingIntent: PendingIntent,
    val remoteInputs: Array<RemoteInput>,
    val replySource: String,
    val isGroup: Boolean,
    val updatedAtMs: Long,
)

/**
 * WeChat Notification Direct-Reply & Passive Message Listener (C04 / C09).
 *
 * - Inspects reply entry in order: standard Notification.actions -> WearableExtender -> CarExtender.
 * - Caches strictly per `sbn.key` (never collapses distinct chats with the same title).
 * - Matches ONLY exact, unique, unexpired handles via [WeChatResolver.isSameChat] + `.singleOrNull()`.
 * - Direct-reply sends return [Outcome.UNVERIFIED] (system handoff only; never auto-retried).
 */
class PortalNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        isConnected = true
        runCatching {
            activeNotifications?.forEach { sbn ->
                if (sbn.packageName == WxPageClassifier.WECHAT_PKG) {
                    indexWeChatNotification(sbn, recordMessage = false)
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && sbn.packageName == WxPageClassifier.WECHAT_PKG) {
            directReplyCache.remove(sbn.key)
        }
        super.onNotificationRemoved(sbn)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val item = CapturedNotification(
            packageName = sbn.packageName.orEmpty(),
            title = title.take(100),
            text = text.take(400),
            postTimeMs = sbn.postTime,
        )
        recentBuffer.add(0, item)
        while (recentBuffer.size > 60) {
            recentBuffer.removeAt(recentBuffer.size - 1)
        }

        if (item.packageName == WxPageClassifier.WECHAT_PKG) {
            indexWeChatNotification(sbn, recordMessage = true)
        }
    }

    private fun indexWeChatNotification(sbn: StatusBarNotification, recordMessage: Boolean) {
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawText = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()
        if (rawTitle.isBlank()) return

        // Strip WeChat unread prefix like "[3条]"
        val cleanChatName = rawTitle.replace(Regex("^\\[\\d+条]\\s*"), "").trim()
        val strippedText = rawText.replace(Regex("^\\[\\d+条]\\s*"), "").trim()
        val colonIdx = strippedText.indexOfFirst { it == ':' || it == '：' }
        val isGroup = colonIdx in 1..20 && !cleanChatName.equals(strippedText.substring(0, colonIdx).trim(), true)
        val sender = if (isGroup) strippedText.substring(0, colonIdx).trim() else cleanChatName
        val body = if (isGroup) strippedText.substring(colonIdx + 1).trim() else strippedText

        val stdActions = notif.actions?.size ?: 0
        val wearActions = runCatching { Notification.WearableExtender(notif).actions.size }.getOrDefault(0)
        val hasCar = extras.containsKey("android.car.EXTENSIONS")

        val reply = findReply(notif)
        val replySource = reply?.third ?: "none"

        WeChatDiagnostics.recordNotificationProbe(
            chatName = cleanChatName,
            actionsCount = stdActions,
            wearActionsCount = wearActions,
            hasCarExtender = hasCar,
            replySource = replySource,
        )

        if (reply != null) {
            val (intent, inputs, source) = reply
            val handle = WeChatDirectReplyHandle(
                sbnKey = sbn.key,
                chatName = cleanChatName,
                pendingIntent = intent,
                remoteInputs = inputs,
                replySource = source,
                isGroup = isGroup,
                updatedAtMs = System.currentTimeMillis(),
            )
            directReplyCache[sbn.key] = handle
            if (directReplyCache.size > 40) {
                val oldest = directReplyCache.entries.minByOrNull { it.value.updatedAtMs }?.key
                if (oldest != null) directReplyCache.remove(oldest)
            }
        }

        if (recordMessage && body.isNotBlank()) {
            runCatching {
                val rt = NativeAgentRuntime.get(applicationContext)
                rt.db.recordWeChatEvent(
                    cleanChatName,
                    strippedText,
                    if (reply != null) "通知直回入口就绪($replySource)" else "已记录来信通知",
                )
                rt.db.recordWeChatMessage(
                    chatName = cleanChatName,
                    sender = sender,
                    content = body,
                    isGroup = isGroup,
                    source = "notify",
                )
                rt.emitEvent("status_changed", JSONObject().put("source", "wechat_notify"))
            }
        }
    }

    /**
     * Searches notification reply entry in strict order:
     * 1. Standard Notification.actions
     * 2. Notification.WearableExtender
     * 3. Notification.CarExtender (Android Auto unreadConversation)
     */
    @Suppress("DEPRECATION")
    private fun findReply(n: Notification): Triple<PendingIntent, Array<RemoteInput>, String>? {
        for (a in n.actions?.toList().orEmpty()) {
            val intent = a.actionIntent
            val inputs = a.remoteInputs
            if (intent != null && !inputs.isNullOrEmpty()) {
                return Triple(intent, inputs, "standard")
            }
        }
        val wearActions = runCatching { Notification.WearableExtender(n).actions }.getOrDefault(emptyList())
        for (a in wearActions) {
            val intent = a.actionIntent
            val inputs = a.remoteInputs
            if (intent != null && !inputs.isNullOrEmpty()) {
                return Triple(intent, inputs, "wearable")
            }
        }
        val car = runCatching { Notification.CarExtender(n).unreadConversation }.getOrNull() ?: return null
        val carIntent = car.replyPendingIntent ?: return null
        val carInput = car.remoteInput ?: return null
        return Triple(carIntent, arrayOf(carInput), "car")
    }

    companion object {
        const val DEFAULT_HANDLE_TTL_MS = 2 * 60 * 60 * 1000L // 2 hours

        @Volatile
        var instance: PortalNotificationListener? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        private val recentBuffer = CopyOnWriteArrayList<CapturedNotification>()
        private val directReplyCache = ConcurrentHashMap<String, WeChatDirectReplyHandle>()

        fun listActiveDirectReplyChats(ttlMs: Long = DEFAULT_HANDLE_TTL_MS): List<String> {
            val now = System.currentTimeMillis()
            return directReplyCache.values
                .filter { now - it.updatedAtMs < ttlMs }
                .sortedByDescending { it.updatedAtMs }
                .map { it.chatName }
        }

        /**
         * Strict, exact, unexpired, unique handle lookup (C04).
         * Returns null if 0 handles match OR if 2+ distinct notifications share the same title.
         */
        fun findHandle(target: Contact, ttlMs: Long = DEFAULT_HANDLE_TTL_MS): WeChatDirectReplyHandle? {
            val now = System.currentTimeMillis()
            return directReplyCache.values
                .filter { now - it.updatedAtMs < ttlMs }
                .filter { WeChatResolver.isSameChat(target, it.chatName) }
                .singleOrNull()
        }

        /**
         * Sends a reply via Android RemoteInput without opening WeChat UI.
         * Because Android only confirms handoff to WeChat, success is honestly reported as [Outcome.UNVERIFIED]
         * and must NEVER be automatically retried via another channel.
         */
        fun sendDirectReply(
            context: Context,
            target: Contact,
            message: String,
            ttlMs: Long = DEFAULT_HANDLE_TTL_MS,
        ): Pair<Outcome, String> {
            val handle = findHandle(target, ttlMs)
                ?: return Outcome.FAILED to "通知栏未找到唯一、未过期的「${target.chatTitle}」直回入口"
            return runCatching {
                val fillIn = Intent()
                val bundle = Bundle()
                for (ri in handle.remoteInputs) {
                    bundle.putCharSequence(ri.resultKey, message)
                }
                RemoteInput.addResultsToIntent(handle.remoteInputs, fillIn, bundle)
                handle.pendingIntent.send(context, 0, fillIn)
                Outcome.UNVERIFIED to "已通过通知直回（${handle.replySource}）向「${handle.chatName}」发起回复（已发起未确认，请按需在微信核对，不会自动重发）"
            }.getOrElse { e ->
                directReplyCache.remove(handle.sbnKey)
                Outcome.FAILED to "通知直回句柄已失效（${e.message}）"
            }
        }

        fun snapshot(packageFilter: String = ""): List<CapturedNotification> {
            return recentBuffer.filter {
                packageFilter.isBlank() || it.packageName == packageFilter
            }
        }
    }
}
