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
import com.codeplant.portal.qq.QqParser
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

data class QqDirectReplyHandle(
    val sbnKey: String,
    val packageName: String,
    val chatName: String,
    val pendingIntent: PendingIntent,
    val remoteInputs: Array<RemoteInput>,
    val replySource: String,
    val isGroup: Boolean,
    val updatedAtMs: Long,
)

data class QqJumpHandle(
    val sbnKey: String,
    val packageName: String,
    val chatName: String,
    val contentIntent: PendingIntent,
    val updatedAtMs: Long,
)

/**
 * QQ / TIM Notification Listener, RemoteInput Direct-Reply & One-Tap Chat Jump Cache (v1.6.0).
 */
class PortalNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        isConnected = true
        runCatching {
            activeNotifications?.forEach { sbn ->
                if (QqParser.isQqPackage(sbn.packageName)) {
                    indexQqNotification(sbn, triggerBot = false)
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
        if (sbn != null && QqParser.isQqPackage(sbn.packageName)) {
            qqReplyCache.remove(sbn.key)
            qqJumpByKey.remove(sbn.key)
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
            title = title.take(120),
            text = text.take(500),
            postTimeMs = sbn.postTime,
        )
        recentBuffer.add(0, item)
        while (recentBuffer.size > 60) {
            recentBuffer.removeAt(recentBuffer.size - 1)
        }

        if (QqParser.isQqPackage(item.packageName)) {
            indexQqNotification(sbn, triggerBot = true)
        }
    }

    private fun indexQqNotification(sbn: StatusBarNotification, triggerBot: Boolean) {
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawText = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()

        val rt = runCatching { NativeAgentRuntime.get(applicationContext) }.getOrNull()
        val selfAliases = QqParser.parseListCsv(rt?.cfg?.qqSelfAliases.orEmpty()).toSet()
        val parsed = QqParser.parseNotification(sbn.packageName.orEmpty(), rawTitle, rawText, selfAliases) ?: return

        val now = System.currentTimeMillis()
        val contentIntent = notif.contentIntent
        if (contentIntent != null) {
            val jump = QqJumpHandle(
                sbnKey = sbn.key,
                packageName = parsed.packageName,
                chatName = parsed.chatName,
                contentIntent = contentIntent,
                updatedAtMs = now,
            )
            qqJumpByKey[sbn.key] = jump
            qqJumpByChat[parsed.chatName.lowercase()] = jump
            trimCache(qqJumpByKey, 50) { it.updatedAtMs }
            trimCache(qqJumpByChat, 50) { it.updatedAtMs }
        }

        val reply = findReply(notif)
        if (reply != null) {
            val (intent, inputs, source) = reply
            qqReplyCache[sbn.key] = QqDirectReplyHandle(
                sbnKey = sbn.key,
                packageName = parsed.packageName,
                chatName = parsed.chatName,
                pendingIntent = intent,
                remoteInputs = inputs,
                replySource = source,
                isGroup = parsed.isGroup,
                updatedAtMs = now,
            )
            trimCache(qqReplyCache, 40) { it.updatedAtMs }
        }

        if (triggerBot && rt != null) {
            rt.qq.onNotificationCaptured(
                sbnKey = sbn.key,
                parsed = parsed,
                hasDirectReply = reply != null,
                replySource = reply?.third ?: "none",
                hasJumpIntent = contentIntent != null,
            )
        }
    }

    private fun <T> trimCache(map: ConcurrentHashMap<String, T>, maxSize: Int, tsOf: (T) -> Long) {
        if (map.size <= maxSize) return
        val oldest = map.entries.minByOrNull { tsOf(it.value) }?.key
        if (oldest != null) map.remove(oldest)
    }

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
        const val DEFAULT_HANDLE_TTL_MS = 2 * 60 * 60 * 1000L

        @Volatile
        var instance: PortalNotificationListener? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        private val recentBuffer = CopyOnWriteArrayList<CapturedNotification>()
        private val qqReplyCache = ConcurrentHashMap<String, QqDirectReplyHandle>()
        private val qqJumpByKey = ConcurrentHashMap<String, QqJumpHandle>()
        private val qqJumpByChat = ConcurrentHashMap<String, QqJumpHandle>()

        fun listActiveQqReplyChats(ttlMs: Long = DEFAULT_HANDLE_TTL_MS): List<String> {
            val now = System.currentTimeMillis()
            return qqReplyCache.values
                .filter { now - it.updatedAtMs < ttlMs }
                .sortedByDescending { it.updatedAtMs }
                .map { it.chatName }
                .distinct()
        }

        fun hasJumpIntent(jumpKey: String, chatName: String, ttlMs: Long = DEFAULT_HANDLE_TTL_MS): Boolean {
            val now = System.currentTimeMillis()
            val byKey = if (jumpKey.isNotBlank()) qqJumpByKey[jumpKey] else null
            if (byKey != null && now - byKey.updatedAtMs < ttlMs) return true
            val byChat = qqJumpByChat[chatName.trim().lowercase()]
            return byChat != null && now - byChat.updatedAtMs < ttlMs
        }

        fun launchJumpIntent(jumpKey: String, chatName: String): Boolean {
            val handle = (if (jumpKey.isNotBlank()) qqJumpByKey[jumpKey] else null)
                ?: qqJumpByChat[chatName.trim().lowercase()]
                ?: return false
            return runCatching {
                handle.contentIntent.send()
                true
            }.getOrElse {
                qqJumpByKey.remove(handle.sbnKey)
                qqJumpByChat.remove(handle.chatName.lowercase())
                false
            }
        }

        fun sendQqDirectReply(
            context: Context,
            chatName: String,
            message: String,
            sbnKey: String = "",
            ttlMs: Long = DEFAULT_HANDLE_TTL_MS,
        ): Pair<Boolean, String> {
            val now = System.currentTimeMillis()
            val handle = (if (sbnKey.isNotBlank()) qqReplyCache[sbnKey] else null)
                ?: qqReplyCache.values
                    .filter { now - it.updatedAtMs < ttlMs && it.chatName.equals(chatName.trim(), ignoreCase = true) }
                    .maxByOrNull { it.updatedAtMs }
                ?: return false to "当前通知栏没有「$chatName」的直回入口（需 QQ 通知开启快捷回复且未清除）"

            return runCatching {
                val fillIn = Intent()
                val bundle = Bundle()
                for (ri in handle.remoteInputs) {
                    bundle.putCharSequence(ri.resultKey, message)
                }
                RemoteInput.addResultsToIntent(handle.remoteInputs, fillIn, bundle)
                handle.pendingIntent.send(context, 0, fillIn)
                true to "已通过 QQ 通知直回（${handle.replySource}）向「${handle.chatName}」发出回复"
            }.getOrElse { e ->
                qqReplyCache.remove(handle.sbnKey)
                false to "QQ 通知直回句柄已失效：${e.message}"
            }
        }

        fun snapshot(packageFilter: String = ""): List<CapturedNotification> {
            return recentBuffer.filter {
                packageFilter.isBlank() || it.packageName == packageFilter
            }
        }
    }
}
