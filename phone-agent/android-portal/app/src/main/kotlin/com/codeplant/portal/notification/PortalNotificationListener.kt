package com.codeplant.portal.notification

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.codeplant.portal.engine.NativeAgentRuntime
import org.json.JSONObject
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

/**
 * In-process Notification Listener (zero external webhook server required).
 * Captures WeChat messages directly into CodePlantDb for standalone review & policy checks.
 */
class PortalNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        isConnected = true
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        isConnected = false
        super.onListenerDisconnected()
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
            text = text.take(300),
            postTimeMs = sbn.postTime,
        )
        recentBuffer.add(0, item)
        while (recentBuffer.size > 50) {
            recentBuffer.removeAt(recentBuffer.size - 1)
        }

        if (item.packageName == "com.tencent.mm") {
            runCatching {
                val rt = NativeAgentRuntime.get(applicationContext)
                val whitelisted = rt.policy.isWeChatWhitelisted(item.title)
                rt.db.recordWeChatEvent(
                    item.title,
                    item.text,
                    if (whitelisted) "命中回复白名单" else "仅监听记录",
                )
                rt.emitEvent("status_changed", JSONObject().put("source", "wechat_notify"))
            }
        }
    }

    companion object {
        @Volatile
        var instance: PortalNotificationListener? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        private val recentBuffer = CopyOnWriteArrayList<CapturedNotification>()

        fun snapshot(packageFilter: String = ""): List<CapturedNotification> {
            return recentBuffer.filter {
                packageFilter.isBlank() || it.packageName == packageFilter
            }
        }
    }
}
