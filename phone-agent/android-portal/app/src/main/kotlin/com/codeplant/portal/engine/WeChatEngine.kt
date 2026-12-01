package com.codeplant.portal.engine

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.codeplant.portal.accessibility.PortalAccessibilityService
import com.codeplant.portal.notification.PortalNotificationListener
import com.codeplant.portal.ui.OverlayController
import com.codeplant.portal.wechat.AccessibilityWxDevice
import com.codeplant.portal.wechat.CallChannel
import com.codeplant.portal.wechat.Contact
import com.codeplant.portal.wechat.Outcome
import com.codeplant.portal.wechat.Resolution
import com.codeplant.portal.wechat.WeChatDiagnostics
import com.codeplant.portal.wechat.WeChatNavigator
import com.codeplant.portal.wechat.WeChatResolver
import com.codeplant.portal.wechat.WxPage
import com.codeplant.portal.wechat.WxPageClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Semi-Auto-First WeChat & Call Engine (C01 / C02 / C03 / C05 / C06 / C07 / C10).
 *
 * Design principles:
 * 1. Mandatory confirmation gate at engine entry across ALL 3 entry points (Command, LLM Tool, UI Button).
 * 2. Strict exact contact resolution via [WeChatResolver] (zero fuzzy/contains/alias-merging guesses).
 * 3. Semi-Auto by default:
 *    - Replies to active chats with a unique, unexpired notification handle use Notification Direct-Reply (Outcome.UNVERIFIED).
 *    - Proactive messages default to Android System Share (`ACTION_SEND` -> WeChat picker) where user picks & sends (Outcome.NEEDS_USER).
 *    - Full-auto state machine ([WeChatNavigator]) runs ONLY when explicitly enabled by the user AND accessibility passes health check.
 *    - Cellular calls use `ACTION_CALL` (if CALL_PHONE granted -> Outcome.UNVERIFIED) or `ACTION_DIAL` (Outcome.NEEDS_USER).
 *    - WeChat calls (Stage 1 Semi-Auto) open & verify the exact target chat page and hand over to the user to tap '+' -> Call (Outcome.NEEDS_USER).
 * 4. Broadcast (`群发`) and Voice-Send (`发语音`) are disabled to prevent wrong-recipient / account-restriction risks.
 * 5. Honest 4-state outcomes: VERIFIED / UNVERIFIED / NEEDS_USER / FAILED. Never auto-retries after tapping Send.
 */
class WeChatEngine(
    private val appContext: Context,
    private val db: CodePlantDb,
    private val cfg: SecureConfigStore,
    private val policy: NativePolicyEngine,
    private val llm: NativeLlmClient,
    private val syncHub: NativeSyncHub,
    private val launchPackage: (String) -> Boolean,
    private val abortCallback: () -> Unit,
) {

    fun loadContactBook(): List<Contact> {
        val arr = db.listWeChatContacts()
        val out = mutableListOf<Contact>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val isGroup = c.optBoolean("isGroup", false)
            val remark = c.optString("remarkName").trim()
            val groupMy = c.optString("groupMyName").trim()
            val groupReal = c.optString("groupRealName").trim()
            val nick = c.optString("nickname").trim()
            val wxId = c.optString("wechatId").trim()

            val chatTitle = if (isGroup) {
                groupMy.ifBlank { groupReal }.ifBlank { remark }
            } else {
                remark.ifBlank { nick }.ifBlank { wxId }
            }
            if (chatTitle.isBlank()) continue
            val searchKey = if (isGroup) groupReal.ifBlank { chatTitle } else wxId.ifBlank { chatTitle }
            val aliases = listOf(remark, groupMy, groupReal, nick, wxId)
                .filter { it.isNotBlank() && it != chatTitle }
                .distinct()
            out.add(Contact(chatTitle = chatTitle, searchKey = searchKey, aliases = aliases, isGroup = isGroup))
        }
        return out
    }

    private suspend fun confirmed(action: String, targetLabel: String, channelLabel: String, content: String): Boolean {
        val detail = buildString {
            appendLine("对象：$targetLabel")
            appendLine("通道：$channelLabel")
            if (content.isNotBlank()) append("内容：$content")
        }.trim()
        return policy.requestConfirmation("确认$action", detail)
    }

    private fun formatResult(
        outcome: Outcome,
        channel: String,
        message: String,
        trace: List<WxPage> = emptyList(),
        extra: JSONObject.() -> Unit = {},
    ): JSONObject {
        WeChatDiagnostics.recordTrace(outcome, message, trace)
        val traceStr = if (trace.isNotEmpty()) "\n轨迹：${trace.joinToString(" → ") { it.name }}" else ""
        val prefix = when (outcome) {
            Outcome.VERIFIED -> "✅"
            Outcome.UNVERIFIED -> "☑️"
            Outcome.NEEDS_USER -> "✋"
            Outcome.FAILED -> "⚠️"
        }
        return JSONObject().apply {
            put("ok", outcome == Outcome.VERIFIED || outcome == Outcome.UNVERIFIED || outcome == Outcome.NEEDS_USER)
            put("outcome", outcome.name)
            put("outcomeZh", outcome.labelZh)
            put("channel", channel)
            put("message", "$prefix [${outcome.labelZh}] $message$traceStr")
            if (outcome == Outcome.FAILED) put("error", message)
            extra()
        }
    }

    /**
     * Semi-auto System Share handoff (C10):
     * Copies text to clipboard as fallback and opens WeChat's native share contact picker with text pre-filled.
     * User picks the recipient and taps Send -> honestly reported as [Outcome.NEEDS_USER].
     */
    suspend fun handoffShare(targetHint: String, text: String): JSONObject {
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("codeplant_wechat_share", text))
            }
        }
        val launched = runCatching {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                setPackage(WxPageClassifier.WECHAT_PKG)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(shareIntent)
            true
        }.getOrDefault(false)

        return if (launched) {
            db.recordWeChatEvent(targetHint.ifBlank { "微信分享选人" }, text, "半自动系统分享待用户发送")
            formatResult(
                Outcome.NEEDS_USER,
                "system_share",
                "已带文拉起微信分享选人页（内容已同步复制剪贴板）。请在微信中选择「${targetHint.ifBlank { "目标联系人" }}」并点击发送。",
            )
        } else {
            formatResult(
                Outcome.FAILED,
                "system_share",
                "拉起微信系统分享失败（请确认已安装微信并允许「后台弹出界面」权限；内容已复制到剪贴板）。",
            )
        }
    }

    /**
     * Unified Text Message Sender (C01 / C03 / C04 / C07 / C10).
     * Routes cleanly:
     * 1. Exact contact resolution (Ambiguous -> stop & show candidates).
     * 2. Determine channel:
     *    - Unique unexpired notification direct-reply handle (if !forceSemiAuto)
     *    - Full-auto state machine (ONLY if !forceSemiAuto && cfg.wechatAutoSendEnabled && a11y connected & healthy)
     *    - Default Semi-Auto System Share (`ACTION_SEND`)
     * 3. Mandatory Confirmation Card showing resolved target, channel, and content.
     * 4. Execute chosen channel with honest 4-state reporting.
     */
    suspend fun sendTextMessage(
        rawTarget: String,
        message: String,
        forceSemiAuto: Boolean = false,
    ): JSONObject {
        val cleanTarget = rawTarget.trim()
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) {
            return formatResult(Outcome.FAILED, "none", "消息内容不能为空")
        }

        // Pure share without target (semi-auto draft)
        if (cleanTarget.isEmpty()) {
            val allow = confirmed("打开微信分享", "由你在微信中选人", "半自动微信系统分享", cleanMsg)
            if (!allow) return formatResult(Outcome.NEEDS_USER, "cancelled", "你已取消本次操作。")
            return handoffShare("", cleanMsg)
        }

        val resolved = WeChatResolver.resolve(cleanTarget, loadContactBook())
        val contact = when (resolved) {
            is Resolution.Unique -> resolved.contact
            is Resolution.Unknown -> resolved.literal
            is Resolution.Ambiguous -> {
                val names = resolved.options.joinToString("、") { it.chatTitle }
                return formatResult(
                    Outcome.NEEDS_USER,
                    "resolver",
                    "通讯录中存在多个匹配「$cleanTarget」的对象：$names。请使用完整备注名重新指定，避免发错人。",
                ) {
                    put("candidates", JSONArray(resolved.options.map { it.chatTitle }))
                }
            }
        }

        val directHandle = if (!forceSemiAuto) PortalNotificationListener.findHandle(contact) else null
        val a11y = PortalAccessibilityService.instance
        val canUseAutoStateMachine = !forceSemiAuto &&
            cfg.wechatAutoSendEnabled &&
            a11y != null &&
            isAccessibilityAllowedForCurrentWeChat()

        val channelChoice = when {
            directHandle != null -> "direct_reply"
            canUseAutoStateMachine -> "state_machine"
            else -> "system_share"
        }
        val channelLabel = when (channelChoice) {
            "direct_reply" -> "通知直回（${directHandle?.replySource}，不打开微信）"
            "state_machine" -> "无障碍状态机（已开启全自动，带核对）"
            else -> "半自动微信系统分享（由你选人并点发送）"
        }

        val allow = confirmed("发送微信消息", contact.chatTitle, channelLabel, cleanMsg)
        if (!allow) {
            return formatResult(Outcome.NEEDS_USER, "cancelled", "你已取消向「${contact.chatTitle}」发送消息。")
        }

        return when (channelChoice) {
            "direct_reply" -> {
                val (outcome, msg) = PortalNotificationListener.sendDirectReply(appContext, contact, cleanMsg)
                if (outcome == Outcome.UNVERIFIED) {
                    db.recordWeChatEvent(contact.chatTitle, cleanMsg, "通知直回已发起未确认")
                    formatResult(Outcome.UNVERIFIED, "direct_reply", msg)
                } else {
                    // Handle expired BEFORE sending -> safe to hand off to semi-auto share (never duplicates!)
                    handoffShare(contact.chatTitle, cleanMsg)
                }
            }

            "state_machine" -> {
                val svc = a11y ?: return handoffShare(contact.chatTitle, cleanMsg)
                OverlayController.show(svc, "微信状态机 → ${contact.chatTitle}", abortCallback)
                try {
                    val nav = WeChatNavigator(AccessibilityWxDevice(svc) { launchPackage(WxPageClassifier.WECHAT_PKG) })
                    val report = nav.send(contact, cleanMsg)
                    if (report.trace.contains(WxPage.UNREADABLE)) {
                        markAccessibilityUnreadableForCurrentWeChat()
                    }
                    when (report.outcome) {
                        Outcome.VERIFIED -> {
                            db.recordWeChatEvent(contact.chatTitle, cleanMsg, "状态机已验证发送")
                            formatResult(Outcome.VERIFIED, "state_machine", report.detail, report.trace)
                        }
                        Outcome.UNVERIFIED -> {
                            // CRITICAL: NEVER fall back or retry after Send was tapped!
                            db.recordWeChatEvent(contact.chatTitle, cleanMsg, "状态机已点击未确认")
                            formatResult(Outcome.UNVERIFIED, "state_machine", report.detail, report.trace)
                        }
                        Outcome.NEEDS_USER -> {
                            // Stopped BEFORE tapping Send (e.g. unreadable or draft present)
                            if (report.trace.contains(WxPage.UNREADABLE)) {
                                val share = handoffShare(contact.chatTitle, cleanMsg)
                                formatResult(
                                    Outcome.NEEDS_USER,
                                    "system_share_fallback",
                                    "${report.detail}。${share.optString("message")}",
                                    report.trace,
                                )
                            } else {
                                formatResult(Outcome.NEEDS_USER, "state_machine", report.detail, report.trace)
                            }
                        }
                        Outcome.FAILED -> formatResult(Outcome.FAILED, "state_machine", report.detail, report.trace)
                    }
                } finally {
                    OverlayController.hide()
                }
            }

            else -> handoffShare(contact.chatTitle, cleanMsg)
        }
    }

    /**
     * Unified Call Router (C01 / C08 / C10):
     * - [CallChannel.ASK_USER]: prompts user to explicitly pick Cellular vs WeChat Voice/Video.
     * - [CallChannel.CELLULAR]: confirmation card -> `ACTION_CALL` (if CALL_PHONE granted -> UNVERIFIED) or `ACTION_DIAL` (NEEDS_USER).
     * - [CallChannel.WECHAT_VOICE] / [CallChannel.WECHAT_VIDEO] / [CallChannel.WECHAT_UNSPECIFIED]:
     *   Stage 1 Semi-Auto: confirmation card -> state machine opens & verifies exact target chat page -> hands over (`NEEDS_USER`)
     *   for user to tap '+' -> Voice/Video Call. Never fakes call initiation!
     */
    suspend fun startCall(rawTarget: String, channel: CallChannel): JSONObject {
        val cleanTarget = rawTarget.trim()
        if (cleanTarget.isEmpty()) {
            return formatResult(Outcome.FAILED, "call", "请提供拨打对象或电话号码")
        }

        if (channel == CallChannel.ASK_USER) {
            return formatResult(
                Outcome.NEEDS_USER,
                "call_disambiguate",
                "「给 $cleanTarget 打电话」未指明通话方式。请明确说出「给 $cleanTarget 打微信语音」「给 $cleanTarget 打微信视频」或提供手机号，也可在「微信」控制台直接点选蜂窝电话 / 微信通话。",
            )
        }

        if (channel == CallChannel.CELLULAR) {
            val digits = cleanTarget.replace(Regex("[^\\d+]"), "")
            if (digits.length < 3) {
                return formatResult(
                    Outcome.NEEDS_USER,
                    "cellular",
                    "未在「$cleanTarget」中识别到有效电话号码。请直接输入手机号，或改用微信通话。",
                )
            }
            val granted = appContext.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val chanLabel = if (granted) "蜂窝电话直拨（ACTION_CALL）" else "系统拨号盘（未授直拨权限，需你点拨出）"
            val allow = confirmed("拨打蜂窝电话", digits, chanLabel, "")
            if (!allow) return formatResult(Outcome.NEEDS_USER, "cancelled", "你已取消拨打 $digits。")

            val intent = Intent(
                if (granted) Intent.ACTION_CALL else Intent.ACTION_DIAL,
                Uri.fromParts("tel", digits, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { appContext.startActivity(intent); true }.getOrDefault(false)
            if (!launched) {
                return formatResult(Outcome.FAILED, "cellular", "拉起系统电话失败，请检查「后台弹出界面」权限。")
            }
            return if (granted) {
                formatResult(Outcome.UNVERIFIED, "cellular_call", "已向系统发起直拨 $digits（请查看通话界面确认接通）")
            } else {
                formatResult(Outcome.NEEDS_USER, "cellular_dial", "已打开系统拨号盘并填入 $digits，请你点击绿色拨号键拨出（授权电话权限后可直拨）")
            }
        }

        // WeChat Voice / Video Call -> Stage 1 Semi-Auto (open & verify exact chat, user taps '+' -> Call)
        val resolved = WeChatResolver.resolve(cleanTarget, loadContactBook())
        val contact = when (resolved) {
            is Resolution.Unique -> resolved.contact
            is Resolution.Unknown -> resolved.literal
            is Resolution.Ambiguous -> {
                val names = resolved.options.joinToString("、") { it.chatTitle }
                return formatResult(
                    Outcome.NEEDS_USER,
                    "resolver",
                    "通讯录中存在多个匹配「$cleanTarget」的联系人：$names。请使用完整备注名重新指定。",
                )
            }
        }

        val kindZh = when (channel) {
            CallChannel.WECHAT_VIDEO -> "微信视频通话"
            CallChannel.WECHAT_VOICE -> "微信语音通话"
            else -> "微信语音/视频通话"
        }
        val allow = confirmed(
            "准备$kindZh（半自动）",
            contact.chatTitle,
            "打开并核对聊天页后交由你点击「+」呼叫",
            "",
        )
        if (!allow) {
            return formatResult(Outcome.NEEDS_USER, "cancelled", "你已取消对「${contact.chatTitle}」的$kindZh。")
        }

        val a11y = PortalAccessibilityService.instance
        if (a11y == null || !isAccessibilityAllowedForCurrentWeChat()) {
            val launched = launchPackage(WxPageClassifier.WECHAT_PKG)
            val reason = if (a11y == null) "无障碍服务未开启" else "当前微信版本无障碍节点检测不可读"
            return formatResult(
                if (launched) Outcome.NEEDS_USER else Outcome.FAILED,
                "wechat_call_manual",
                if (launched) "$reason，已为你打开微信，请手动进入「${contact.chatTitle}」点击右下角「+」发起$kindZh。" else "拉起微信失败，请检查「后台弹出界面」权限。",
            )
        }

        OverlayController.show(a11y, "打开会话 → ${contact.chatTitle}", abortCallback)
        return try {
            val nav = WeChatNavigator(AccessibilityWxDevice(a11y) { launchPackage(WxPageClassifier.WECHAT_PKG) })
            val report = nav.openChatForSemiAutoCall(contact, kindZh)
            if (report.trace.contains(WxPage.UNREADABLE)) {
                markAccessibilityUnreadableForCurrentWeChat()
            }
            formatResult(report.outcome, "wechat_call_semi_auto", report.detail, report.trace)
        } finally {
            OverlayController.hide()
        }
    }

    /**
     * C02: Explicitly disabled to avoid wrong-recipient & account-restriction risks.
     */
    fun broadcastDisabledResponse(): JSONObject = formatResult(
        Outcome.FAILED,
        "disabled",
        "当前版本已停用微信批量群发功能，以防止发错对象及触发账号限制。请逐条发送。",
    )

    /**
     * C02: Explicitly disabled in this phase.
     */
    fun voiceSendDisabledResponse(): JSONObject = formatResult(
        Outcome.FAILED,
        "disabled",
        "当前版本已停用微信自动语音/变声发送功能，请使用文字消息通道。",
    )

    /**
     * Runs a live accessibility health check against WeChat's current window (C06/C07).
     * Caches readability per installed WeChat version.
     */
    suspend fun runWeChatHealthCheck(): JSONObject {
        val wxVer = WeChatDiagnostics.getWeChatVersion(appContext)
        val a11y = PortalAccessibilityService.instance
            ?: return JSONObject()
                .put("ok", false)
                .put("readable", false)
                .put("wechatVersion", wxVer)
                .put("message", "无障碍服务未开启，当前将默认使用「通知直回 + 半自动系统分享」通道。")

        val dev = AccessibilityWxDevice(a11y) { launchPackage(WxPageClassifier.WECHAT_PKG) }
        val snap = dev.observe()
        val readable = when (snap.page) {
            WxPage.MAIN -> WxPageClassifier.isMainPageHealthy(snap.pkg, snap.nodes)
            WxPage.CHAT, WxPage.MORE_PANEL, WxPage.SEARCH -> snap.nodes.count { it.label.isNotEmpty() } >= 3
            WxPage.UNREADABLE -> false
            else -> null
        }

        val msg = when (readable) {
            true -> {
                cfg.wechatA11yHealthVersion = wxVer
                cfg.wechatA11yReadable = true
                WeChatDiagnostics.recordHealth("可读（page=${snap.page.name}, nodes=${snap.nodes.size}, wx=$wxVer）")
                "✅ 节点树可读（当前页：${snap.page.name}，有效文本节点 ${snap.nodes.count { it.label.isNotEmpty() }} 个，微信 $wxVer）。"
            }
            false -> {
                markAccessibilityUnreadableForCurrentWeChat()
                "⚠️ 当前微信页面节点树不可读（page=${snap.page.name}，有效文本节点 ${snap.nodes.count { it.label.isNotEmpty() }} 个）。已自动降级为「半自动系统分享」通道。"
            }
            null -> {
                WeChatDiagnostics.recordHealth("待微信在前台时检测（当前 pkg=${snap.pkg.ifBlank { "非微信" }}）")
                "ℹ️ 请先让微信停在主页，再回来点此检测（当前前台并非微信窗口）。"
            }
        }
        return JSONObject()
            .put("ok", readable != false)
            .put("readable", readable ?: cfg.wechatA11yReadable)
            .put("page", snap.page.name)
            .put("wechatVersion", wxVer)
            .put("message", msg)
    }

    fun exportDiagnostics(): JSONObject {
        val a11y = PortalAccessibilityService.instance
        val liveSnap = if (a11y != null) {
            val (pkg, nodes) = a11y.captureStrictWeChatNodes()
            val page = WxPageClassifier.classify(pkg, nodes)
            com.codeplant.portal.wechat.WxSnapshot(pkg = pkg, page = page, nodes = nodes)
        } else {
            null
        }
        return WeChatDiagnostics.exportReport(appContext, liveSnap)
    }

    private fun isAccessibilityAllowedForCurrentWeChat(): Boolean {
        val wxVer = WeChatDiagnostics.getWeChatVersion(appContext)
        if (cfg.wechatA11yHealthVersion.isNotBlank() && cfg.wechatA11yHealthVersion == wxVer) {
            return cfg.wechatA11yReadable
        }
        // WeChat version changed -> allow re-check cleanly!
        return true
    }

    private fun markAccessibilityUnreadableForCurrentWeChat() {
        val wxVer = WeChatDiagnostics.getWeChatVersion(appContext)
        cfg.wechatA11yHealthVersion = wxVer
        cfg.wechatA11yReadable = false
        WeChatDiagnostics.recordHealth("不可读（已标记降级，微信版本 $wxVer）")
    }

    // ==================== Passive Message Archive & Project Timeline (Local DB Only) ====================

    suspend fun scrapeAndOrganizeChat(
        chatName: String,
        uploadFeishu: Boolean = false,
    ): JSONObject {
        val passive = db.listWeChatMessages(chatName, 30)
        val mergedLines = LinkedHashSet<String>()
        for (i in 0 until passive.length()) {
            val m = passive.getJSONObject(i)
            mergedLines.add("[${m.optString("createdAt").replace('T', ' ').take(16)}] ${m.optString("sender")}: ${m.optString("content")}")
        }
        if (mergedLines.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "暂未捕获到「$chatName」的微信通知消息记录（请确认已开启通知监听并允许微信通知显示详情）。")
        }

        val allText = mergedLines.joinToString("\n")
        val urls = Regex("https?://[^\\s\\u4e00-\\u9fa5]+").findAll(allText).map { it.value }.distinct().toList()
        val digest = buildString {
            appendLine("# 微信消息本地归档摘要：${chatName.ifBlank { "全部会话" }} (${CodePlantDb.todayDateStr()})")
            appendLine("- 采集条数：${mergedLines.size} 条 | 提取链接：${urls.size} 个")
            if (urls.isNotEmpty()) {
                appendLine()
                appendLine("## 关键链接")
                urls.forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("## 消息要点")
            mergedLines.take(40).forEach { appendLine("- $it") }
        }

        db.saveItem(
            kind = "kb",
            category = "notes",
            title = "微信归档｜${chatName.ifBlank { "全部会话" }} (${CodePlantDb.todayDateStr()})",
            content = digest,
            tags = "微信归档,${chatName.ifBlank { "消息" }}",
            source = "wechat_notify_archive",
        )
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("wechat_digest", digest))
            }
        }

        var feishuNote = ""
        if (uploadFeishu) {
            val allowUpload = policy.requestConfirmation(
                "确认上传飞书（含他人聊天隐私）",
                "即将把「${chatName.ifBlank { "全部会话" }}」的 ${mergedLines.size} 条消息摘要上传至飞书群机器人，请确认不含敏感隐私。",
            )
            if (!allowUpload) {
                feishuNote = "\n飞书上传：已按你的选择取消（仅保存在本地知识库）"
            } else {
                val pr = syncHub.pushToFeishu("微信归档：${chatName.ifBlank { "全部会话" }}", digest)
                feishuNote = "\n飞书上传：${if (pr.optBoolean("ok")) "✅" else "⚠️"} ${pr.optString("message")}"
            }
        }

        return JSONObject()
            .put("ok", true)
            .put("count", mergedLines.size)
            .put("urlCount", urls.size)
            .put("digest", digest)
            .put("message", "✅ 已归档 ${mergedLines.size} 条本地捕获消息（含 ${urls.size} 条链接），已存入知识库并复制到剪贴板。$feishuNote")
    }

    suspend fun extractTimelineFromChat(chatName: String, projectName: String = ""): JSONObject {
        val msgs = db.listWeChatMessages(chatName, 35)
        if (msgs.length() == 0) {
            return JSONObject().put("ok", false).put("error", "暂无「$chatName」的聊天捕捉记录。")
        }
        val transcript = buildString {
            for (i in 0 until msgs.length()) {
                val m = msgs.getJSONObject(i)
                appendLine("[${m.optString("createdAt")}] ${m.optString("sender")}: ${m.optString("content")}")
            }
        }
        val proj = projectName.ifBlank { chatName }
        val created = JSONArray()

        val sys = """你是项目推进助理。请从微信聊天记录中提取明确的事件节点、对接人、提醒时间（YYYY-MM-DD HH:mm格式，参考当前时间 ${CodePlantDb.isoNow()}），并模仿当事人的说话风格（${cfg.ownerSpeakingStyle}）起草一条温和礼貌的提醒草稿。
严格返回 JSON 数组，每项包含：targetPerson, milestoneTitle, remindAt, draftMessage。"""
        val llmMsgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", "群名：$chatName\n聊天记录：\n$transcript"))
        val res = llm.chatWithFailover(llmMsgs, null, 700)
        if (res.ok) {
            val raw = res.text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val arr = runCatching { JSONArray(raw) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                for (i in 0 until arr.length().coerceAtMost(6)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("milestoneTitle").trim()
                    if (title.isBlank()) continue
                    val target = o.optString("targetPerson").trim()
                    val remindAt = o.optString("remindAt").trim().ifBlank { defaultRemindIsoPlusHours(2) }
                    val draft = o.optString("draftMessage").trim().ifBlank { composePoliteReminderText(target, title, remindAt) }
                    created.put(db.addWeChatTimeline(proj, chatName, target, title, remindAt, "模仿当事人温和风", draft, false))
                }
            }
        }

        if (created.length() == 0) {
            val timeRegex = Regex("(今天|明天|后天|周[一二三四五六日天]|\\d{1,2}月\\d{1,2}日|\\d{1,2}[:：]\\d{2}|\\d{1,2}点)")
            for (i in 0 until msgs.length()) {
                val m = msgs.getJSONObject(i)
                val body = m.optString("content")
                if (timeRegex.containsMatchIn(body) || Regex("交|对齐|评审|联调|上线|确认|发一下|进度").containsMatchIn(body)) {
                    val target = m.optString("sender").ifBlank { "相关同学" }
                    val remindAt = inferRemindTimeFromText(body)
                    val title = body.take(28)
                    val draft = composePoliteReminderText(target, title, remindAt)
                    created.put(db.addWeChatTimeline(proj, chatName, target, title, remindAt, "模仿当事人温和风", draft, false))
                    if (created.length() >= 3) break
                }
            }
        }

        return if (created.length() > 0) {
            JSONObject()
                .put("ok", true)
                .put("timelines", created)
                .put("message", "✅ 已从「$chatName」生成 ${created.length()} 个项目时间线节点（到点会发本地通知，由你确认后发送）。")
        } else {
            JSONObject().put("ok", false).put("error", "暂未识别到明确时间节点，可点击「＋ 手动添加」设定。")
        }
    }

    fun composePoliteReminderText(targetPerson: String, milestoneTitle: String, remindAt: String): String {
        val mentionPrefix = if (targetPerson.isNotBlank() && targetPerson != "相关同学") "@$targetPerson " else ""
        val timeHint = remindAt.replace("T", " ").takeLast(5)
        return "${mentionPrefix}辛苦啦~ 温和跟进一下【$milestoneTitle】节点（原定 $timeHint 左右），方便的话麻烦同步下最新进展，有需要我配合的地方随时喊我哈"
    }

    suspend fun triggerTimelineReminder(timelineId: Long): JSONObject {
        val item = db.getWeChatTimelineById(timelineId)
            ?: return formatResult(Outcome.FAILED, "timeline", "未找到该时间线节点")
        val chatName = item.optString("chatName")
        val target = item.optString("targetPerson")
        val draft = item.optString("draftMessage").ifBlank {
            composePoliteReminderText(target, item.optString("milestoneTitle"), item.optString("remindAt"))
        }
        val res = sendTextMessage(chatName, draft, forceSemiAuto = true)
        if (res.optString("outcome") in setOf(Outcome.VERIFIED.name, Outcome.UNVERIFIED.name, Outcome.NEEDS_USER.name) &&
            res.optString("channel") != "cancelled"
        ) {
            db.updateWeChatTimeline(timelineId, status = "notified")
        }
        return res
    }

    private fun defaultRemindIsoPlusHours(hours: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.HOUR_OF_DAY, hours)
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(cal.time)
    }

    private fun inferRemindTimeFromText(text: String): String {
        val cal = Calendar.getInstance()
        if (text.contains("明天")) cal.add(Calendar.DAY_OF_YEAR, 1)
        else if (text.contains("后天")) cal.add(Calendar.DAY_OF_YEAR, 2)
        val hm = Regex("(\\d{1,2})[:：](\\d{2})").find(text)
        val oclock = Regex("(\\d{1,2})点").find(text)
        when {
            hm != null -> {
                cal.set(Calendar.HOUR_OF_DAY, (hm.groupValues[1].toIntOrNull() ?: 10).coerceIn(8, 22))
                cal.set(Calendar.MINUTE, (hm.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59))
            }
            oclock != null -> {
                var h = oclock.groupValues[1].toIntOrNull() ?: 10
                if ((text.contains("下午") || text.contains("晚上")) && h in 1..11) h += 12
                cal.set(Calendar.HOUR_OF_DAY, h.coerceIn(8, 22))
                cal.set(Calendar.MINUTE, 0)
            }
            else -> cal.add(Calendar.HOUR_OF_DAY, 2)
        }
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(cal.time)
    }
}
