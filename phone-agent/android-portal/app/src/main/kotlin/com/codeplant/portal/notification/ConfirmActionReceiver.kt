package com.codeplant.portal.notification

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.codeplant.portal.engine.NativeAgentRuntime
import org.json.JSONObject

/**
 * Resolves sensitive action confirmations directly in-process inside NativePolicyEngine.
 */
class ConfirmActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONFIRM) return
        val confirmId = intent.getStringExtra("confirmId") ?: return
        val allow = intent.getBooleanExtra("allow", false)
        val notifId = intent.getIntExtra("notifId", -1)

        if (notifId >= 0) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
        }

        runCatching {
            val rt = NativeAgentRuntime.get(context.applicationContext)
            rt.policy.resolve(confirmId, allow)
            rt.emitEvent("status_changed", JSONObject().put("confirmId", confirmId).put("allow", allow))
        }
    }

    companion object {
        const val ACTION_CONFIRM = "com.codeplant.portal.ACTION_CONFIRM"
    }
}
