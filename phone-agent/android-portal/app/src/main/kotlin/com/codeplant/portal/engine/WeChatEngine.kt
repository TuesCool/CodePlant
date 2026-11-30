package com.codeplant.portal.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.codeplant.portal.accessibility.PortalAccessibilityService
import com.codeplant.portal.notification.PortalNotificationListener
import com.codeplant.portal.ui.OverlayController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 4-Layer Safe Hybrid WeChat Full-Operations Engine (Zero Root, Zero Ban Risk):
 * - Layer 1: Android Official Notification.RemoteInput Direct-Reply (<150ms, zero screen opening!)
 * - Layer 2: Structural State-Machine WeChat Macros (Chat, Native @Single/@Multi/@All, Voice+Changer, Call, Scrape)
 * - Layer 3: Vision Grounding Fallback (handled by NativeAgentRuntime)
 * - Layer 4: Passive Notification Collector + Project Milestone Timeline + Polite Owner-Style Auto @Reminder!
 */
class WeChatEngine(
    private val appContext: Context,
    private val db: CodePlantDb,
    private val cfg: SecureConfigStore,
    private val llm: NativeLlmClient,
    private val syncHub: NativeSyncHub,
    private val voice: VoiceSynthEngine,
    private val launchPackage: (String) -> Boolean,
    private val abortCallback: () -> Unit,
) {

    fun lookupAliases(query: String): List<String> {
        val q = query.trim().lowercase()
        val out = mutableListOf<String>()
        val contacts = db.listWeChatContacts()
        for (i in 0 until contacts.length()) {
            val c = contacts.getJSONObject(i)
            val fields = listOf(
                c.optString("remarkName"),
                c.optString("groupMyName"),
                c.optString("groupRealName"),
                c.optString("nickname"),
                c.optString("wechatId"),
                c.optString("tags"),
            ).filter { it.isNotBlank() }
            if (fields.any { it.lowercase().contains(q) || q.contains(it.lowercase()) }) {
                out.addAll(fields)
            }
        }
        return out.distinct()
    }

    /**
     * Smart Hybrid Text / @Mention Send:
     * - If no native '@' picker is required AND Layer 1 RemoteInput handle exists -> Instant Zero-UI Direct Reply!
     * - Otherwise -> Calm human-paced Layer 2 Structural WeChat Macro (supporting native @single / @multi / @all)!
     */
    suspend fun sendChatOrMention(
        target: String,
        message: String,
        mentions: List<String> = emptyList(),
        preferDirectReply: Boolean = true,
    ): JSONObject {
        val aliases = lookupAliases(target)

        // Layer 1: Official Android Notification.RemoteInput (0ms UI opening, 100% immune to WeChat layout changes!)
        if (preferDirectReply && mentions.isEmpty()) {
            val (ok, msg) = PortalNotificationListener.sendDirectReply(appContext, target, message, aliases)
            if (ok) {
                db.recordWeChatEvent(target, message, "通知直回成功")
                return JSONObject().put("ok", true).put("layer", "L1_RemoteInput").put("message", msg)
            }
        }

        // Layer 2: Structural State-Machine Accessibility Engine
        val a11y = PortalAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "通知栏无活跃直回会话且无障碍控屏未开启，请先前往「设置」开启无障碍服务。")

        OverlayController.show(a11y, if (mentions.isNotEmpty()) "群@ → $target" else "微信 → $target", abortCallback)
        return try {
            val res = if (mentions.isNotEmpty()) {
                a11y.wechatMentionSendMacro(target, mentions, message, aliases) { launchPackage("com.tencent.mm") }
            } else {
                a11y.wechatSendMacro(target, message, true, aliases) { launchPackage("com.tencent.mm") }
            }
            val trace = if (res.steps.isNotEmpty()) "\n链路：${res.steps.joinToString(" → ")}" else ""
            JSONObject()
                .put("ok", res.ok)
                .put("layer", "L2_Structural")
                .put("message", "${if (res.ok) "✅" else "⚠️"} ${res.message}$trace")
        } finally {
            OverlayController.hide()
        }
    }

    /**
     * Synthesizes voice (with voice-changer preset or optional Voice-Clone API) and sends a real WeChat voice bubble!
     */
    suspend fun sendVoiceMessage(target: String, text: String, preset: String = ""): JSONObject {
        val a11y = PortalAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "发送微信语音需要开启「无障碍控屏服务」。")
        val synth = voice.synthesizeToAudioFile(text, preset)
            ?: return JSONObject().put("ok", false).put("error", "语音合成失败，请检查系统中文 TTS 或语音克隆配置。")

        val (audioFile, durationMs) = synth
        val aliases = lookupAliases(target)
        OverlayController.show(a11y, "🎙️ 语音 → $target", abortCallback)
        return try {
            val res = a11y.wechatVoiceSendMacro(
                contact = target,
                durationMs = durationMs,
                contactAliases = aliases,
                launchWeChat = { launchPackage("com.tencent.mm") },
                playVoiceNow = { voice.playAudioFileAsync(audioFile) },
            )
            voice.stopPlayback()
            val trace = if (res.steps.isNotEmpty()) "\n链路：${res.steps.joinToString(" → ")}" else ""
            JSONObject()
                .put("ok", res.ok)
                .put("message", "${if (res.ok) "✅" else "⚠️"} ${res.message}$trace")
        } finally {
            voice.stopPlayback()
            OverlayController.hide()
        }
    }

    /**
     * Initiates either a System Phone Dial (zero UI fragility!) or a WeChat Voice/Video Call.
     */
    suspend fun startCall(target: String, mode: String): JSONObject {
        val cleanMode = mode.lowercase()
        // Direct System Phone Dialer if target is a phone number or mode == "phone"
        val digits = target.replace(Regex("[^\\d+]"), "")
        if (cleanMode == "phone" || (digits.length in 7..15 && !target.contains("微信"))) {
            if (digits.length < 3) {
                return JSONObject().put("ok", false).put("error", "请提供有效电话号码（或说「给某某打微信语音电话」）")
            }
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { appContext.startActivity(dialIntent); true }.getOrDefault(false)
            return JSONObject()
                .put("ok", launched)
                .put("message", if (launched) "📞 已通过系统原生拨号直连 $digits（免控屏布局误差）" else "拉起拨号盘失败")
        }

        val a11y = PortalAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error", "微信语音/视频通话需要开启无障碍控屏服务。")
        val aliases = lookupAliases(target)
        val isVideo = cleanMode == "video"
        OverlayController.show(a11y, "📞 ${if (isVideo) "视频" else "语音"} → $target", abortCallback)
        return try {
            val res = a11y.wechatCallMacro(target, isVideo, aliases) { launchPackage("com.tencent.mm") }
            val trace = if (res.steps.isNotEmpty()) "\n链路：${res.steps.joinToString(" → ")}" else ""
            JSONObject().put("ok", res.ok).put("message", "${if (res.ok) "✅" else "⚠️"} ${res.message}$trace")
        } finally {
            OverlayController.hide()
        }
    }

    /**
     * Human-paced Batch Group Broadcast (2.2s spacing between recipients to stay safe & natural).
     */
    suspend fun broadcastSend(recipients: List<String>, message: String): JSONObject {
        val cleanList = recipients.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(15)
        if (cleanList.isEmpty()) return JSONObject().put("ok", false).put("error", "未解析到群发对象列表")
        val results = mutableListOf<String>()
        var okCount = 0
        for ((idx, r) in cleanList.withIndex()) {
            val out = sendChatOrMention(r, message, emptyList(), preferDirectReply = true)
            if (out.optBoolean("ok")) {
                okCount++
                results.add("✅ $r (${out.optString("layer")})")
            } else {
                results.add("⚠️ $r：${out.optString("error").ifBlank { out.optString("message") }}")
            }
            if (idx < cleanList.lastIndex) delay(2_200L)
        }
        return JSONObject()
            .put("ok", okCount > 0)
            .put("message", "📨 群发完成（成功 $okCount/${cleanList.size}）：\n${results.joinToString("\n")}")
    }

    /**
     * Scrapes + merges passive notification history & active chat scroll, categorizes URLs/events,
     * copies digest to clipboard, saves to Knowledge Base, and optionally uploads to Feishu!
     */
    suspend fun scrapeAndOrganizeChat(
        chatName: String,
        maxScrolls: Int = 2,
        uploadFeishu: Boolean = false,
    ): JSONObject {
        val passive = db.listWeChatMessages(chatName, 30)
        val mergedLines = LinkedHashSet<String>()
        for (i in 0 until passive.length()) {
            val m = passive.getJSONObject(i)
            mergedLines.add("[${m.optString("createdAt").replace('T', ' ').take(16)}] ${m.optString("sender")}: ${m.optString("content")}")
        }

        val a11y = PortalAccessibilityService.instance
        if (a11y != null) {
            OverlayController.show(a11y, "📥 抓取归类「$chatName」...", abortCallback)
            try {
                val (res, scraped) = a11y.wechatScrapeChatMacro(chatName, maxScrolls, lookupAliases(chatName)) {
                    launchPackage("com.tencent.mm")
                }
                if (res.ok) {
                    scraped.forEach { line ->
                        mergedLines.add(line)
                        db.recordWeChatMessage(chatName, "屏幕抓取", line, isGroup = true, source = "scrape")
                    }
                }
            } finally {
                OverlayController.hide()
            }
        }

        if (mergedLines.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "暂未获取到「$chatName」的消息记录（请开启微信通知监听或无障碍控屏后重试）。")
        }

        val allText = mergedLines.joinToString("\n")
        val urls = Regex("https?://[^\\s\\u4e00-\\u9fa5]+").findAll(allText).map { it.value }.distinct().toList()

        val digest = buildString {
            appendLine("# 微信群/聊天内容归类摘要：$chatName (${CodePlantDb.todayDateStr()})")
            appendLine("- 采集条数：${mergedLines.size} 条 | 提取链接：${urls.size} 个")
            if (urls.isNotEmpty()) {
                appendLine()
                appendLine("## 关键链接")
                urls.forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("## 聊天要点原文")
            mergedLines.take(40).forEach { appendLine("- $it") }
        }

        // Save into KB + copy to clipboard
        db.saveItem(
            kind = "kb",
            category = "notes",
            title = "微信归档｜$chatName (${CodePlantDb.todayDateStr()})",
            content = digest,
            tags = "微信归档,$chatName",
            source = "wechat_scrape",
        )
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("wechat_digest", digest))
            }
        }

        var feishuNote = ""
        if (uploadFeishu) {
            val pr = syncHub.pushToFeishu("微信群归档：$chatName", digest)
            feishuNote = "\n飞书上传：${if (pr.optBoolean("ok")) "✅" else "⚠️"} ${pr.optString("message")}"
        }

        return JSONObject()
            .put("ok", true)
            .put("count", mergedLines.size)
            .put("urlCount", urls.size)
            .put("digest", digest)
            .put("message", "✅ 已抓取「$chatName」${mergedLines.size} 条内容（含 ${urls.size} 条链接），已自动归类存入知识库并复制到剪贴板！$feishuNote")
    }

    /**
     * Extracts project milestones & time nodes from captured WeChat messages (LLM + regex offline fallback)
     * and generates polite owner-style scheduled @reminder timelines!
     */
    suspend fun extractTimelineFromChat(chatName: String, projectName: String = ""): JSONObject {
        val msgs = db.listWeChatMessages(chatName, 35)
        if (msgs.length() == 0) {
            return JSONObject().put("ok", false).put("error", "暂无「$chatName」的聊天捕捉记录。可先开启微信通知监听，或点「抓取归类」后再生成时间线。")
        }
        val transcript = buildString {
            for (i in 0 until msgs.length()) {
                val m = msgs.getJSONObject(i)
                appendLine("[${m.optString("createdAt")}] ${m.optString("sender")}: ${m.optString("content")}")
            }
        }
        val proj = projectName.ifBlank { chatName }
        val created = JSONArray()

        // Try LLM extraction first
        val sys = """你是项目推进助理。请从微信聊天记录中提取明确的事件节点、对接人、提醒时间（YYYY-MM-DD HH:mm格式，参考当前时间 ${CodePlantDb.isoNow()}），并模仿当事人的说话风格（${cfg.ownerSpeakingStyle}）起草一条温和、守规矩、礼貌的群内 @提醒 消息。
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

        // Offline smart regex fallback if LLM not configured or returned empty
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
                .put("message", "✅ 已从「$chatName」捕捉并生成 ${created.length()} 个项目推进时间线节点，到点将按你的说话风格温和 @对方提醒！")
        } else {
            JSONObject().put("ok", false).put("error", "当前消息中暂未识别到明确时间节点，你也可以点击「＋ 新建时间线」手动设定到点 @提醒。")
        }
    }

    fun composePoliteReminderText(targetPerson: String, milestoneTitle: String, remindAt: String): String {
        val mentionPrefix = if (targetPerson.isNotBlank() && targetPerson != "相关同学") "@$targetPerson " else ""
        val timeHint = remindAt.replace("T", " ").takeLast(5)
        return "${mentionPrefix}辛苦啦~ 温和跟进一下【$milestoneTitle】节点（原定 $timeHint 左右），方便的话麻烦同步下最新进展，有需要我配合的地方随时喊我哈"
    }

    suspend fun triggerTimelineReminder(timelineId: Long): JSONObject {
        val item = db.getWeChatTimelineById(timelineId)
            ?: return JSONObject().put("ok", false).put("error", "未找到该时间线节点")
        val chatName = item.optString("chatName")
        val target = item.optString("targetPerson")
        val draft = item.optString("draftMessage").ifBlank {
            composePoliteReminderText(target, item.optString("milestoneTitle"), item.optString("remindAt"))
        }
        val mentions = if (target.isNotBlank() && target != "相关同学") listOf(target) else emptyList()
        val res = sendChatOrMention(chatName, draft.removePrefix("@$target").trim(), mentions, preferDirectReply = mentions.isEmpty())
        if (res.optBoolean("ok")) {
            db.updateWeChatTimeline(timelineId, status = "sent")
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
