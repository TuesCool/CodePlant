package com.codeplant.portal.engine

import com.codeplant.portal.accessibility.PrunedUiNode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class PolicyDecision {
    data object Allow : PolicyDecision()
    data class Block(val reason: String) : PolicyDecision()
    data class Handoff(val reason: String) : PolicyDecision()
    data class Confirm(val title: String, val detail: String) : PolicyDecision()
}

data class PendingConfirmItem(
    val id: String,
    val title: String,
    val detail: String,
    val createdAt: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("detail", detail)
        .put("createdAt", createdAt)
}

/**
 * Code-enforced 4-level security & privacy policy engine (never relies solely on LLM prompts):
 * - BLOCK: own UI + banking/payment/password-manager blacklist (refuses read & upload!)
 * - HANDOFF: password fields / payment / OTP / biometrics (pauses & returns control to user)
 * - CONFIRM: sensitive writes/video calls/deletes
 * - ALLOW: safe reads & whitelisted actions
 */
class NativePolicyEngine(
    private val cfg: SecureConfigStore,
    private val onNotifyConfirm: ((PendingConfirmItem) -> Unit)? = null,
) {
    private val pending = ConcurrentHashMap<String, PendingConfirmItem>()
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val defaultBlacklist = setOf(
        "com.eg.android.AlipayGphone",
        "com.icbc",
        "com.chinamworld.main",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.bankcomm.Bankcomm",
        "com.keepassdroid",
        "keepass2android.keepass2android",
        "com.x8bit.bitwarden",
        "com.agilebits.onepassword",
    )

    private val handoffKeywords = listOf(
        "支付密码", "输入密码", "确认支付", "立即付款", "指纹验证", "面容验证",
        "刷脸支付", "短信验证码", "获取验证码", "银行卡号", "转账金额",
    )

    fun isBlacklistedPackage(pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        return clean in defaultBlacklist || clean.contains("bank", ignoreCase = true) && clean.contains("pay", ignoreCase = true)
    }

    fun inspectScreenPrivacy(pkg: String, nodes: List<PrunedUiNode>): PolicyDecision {
        if (isBlacklistedPackage(pkg)) {
            return PolicyDecision.Block("当前应用 ($pkg) 在金融/隐私黑名单中，已按安全策略拒绝读屏与上传。")
        }
        val hasPassword = nodes.any { it.isPassword }
        if (hasPassword) {
            return PolicyDecision.Handoff("检测到密码输入框，为保护隐私已暂停自动化且未上传界面，请手动完成后继续。")
        }
        val combined = nodes.joinToString(" ") { "${it.text} ${it.desc}" }
        val hitKw = handoffKeywords.firstOrNull { combined.contains(it) }
        if (hitKw != null) {
            return PolicyDecision.Handoff("检测到敏感页面关键词「$hitKw」（支付/验证），已自动交还您亲自操作。")
        }
        return PolicyDecision.Allow
    }

    fun checkAction(toolName: String, summary: String, foregroundPkg: String): PolicyDecision {
        if (isBlacklistedPackage(foregroundPkg)) {
            return PolicyDecision.Block("黑名单应用 ($foregroundPkg) 禁止自动化操作")
        }
        // WeChat send & call enforce their own resolved-target confirmation gate inside WeChatEngine (avoid double prompts).
        if (toolName in setOf("wechat_send", "wechat_call")) {
            return PolicyDecision.Allow
        }
        if (Regex("视频通话|打视频|video\\s*call|转账|付款|确认支付|删除全部|卸载", RegexOption.IGNORE_CASE).containsMatchIn(summary)) {
            return PolicyDecision.Confirm("敏感操作确认", "Agent 请求执行：$summary（前台：$foregroundPkg）")
        }
        if (cfg.confirmMode == "step" && toolName in setOf("tap_element", "tap_xy", "input_text")) {
            return PolicyDecision.Confirm("逐步确认模式", "确认执行 $toolName：$summary")
        }
        return PolicyDecision.Allow
    }

    suspend fun requestConfirmation(title: String, detail: String, timeoutMs: Long = 60_000L): Boolean {
        val id = UUID.randomUUID().toString()
        val item = PendingConfirmItem(id, title, detail, CodePlantDb.isoNow())
        val deferred = CompletableDeferred<Boolean>()
        pending[id] = item
        waiters[id] = deferred
        onNotifyConfirm?.invoke(item)
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        pending.remove(id)
        waiters.remove(id)
        return result
    }

    fun resolve(id: String, allow: Boolean): Boolean {
        pending.remove(id)
        val w = waiters.remove(id) ?: return false
        return w.complete(allow)
    }

    fun listPendingJson(): JSONArray = JSONArray().apply {
        pending.values.forEach { put(it.toJson()) }
    }

    fun isWeChatWhitelisted(contact: String): Boolean {
        val list = cfg.wechatWhitelist.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
        return list.any { contact.contains(it) }
    }
}
