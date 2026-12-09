package com.codeplant.portal.engine

import java.util.Locale

data class PlanStep(
    val id: Int,
    val title: String,
    val status: String = "pending", // pending | in_progress | done | failed | skipped
    val note: String = "",
)

data class ExecutionLogEntry(
    val stepNum: Int,
    val toolName: String,
    val briefArgs: String,
    val ok: Boolean,
    val briefResult: String,
)

data class DraftAppendResult(
    val draftId: String,
    val addedParagraphs: Int,
    val addedChars: Int,
    val totalParagraphs: Int,
    val totalChars: Int,
    val tailPreview: String,
)

data class FeedbackDecision(
    val ok: Boolean,
    val progressed: Boolean,
    val stagnationCount: Int,
    val consecutiveFailures: Int,
    val shouldPauseForUser: Boolean,
    val feedbackHint: String,
    val feedbackPrompt: String,
)

/**
 * Lossless deduplicating buffer for assembling long scrolled articles across many screen captures.
 * Pure Kotlin (no android.* / org.json.*) so JVM unit tests run cleanly.
 */
class ArticleDraftBuffer {
    private val store = LinkedHashMap<String, MutableList<String>>()
    private val seenLong = HashMap<String, HashSet<String>>()

    private fun normalizeKey(s: String): String = s
        .trim()
        .replace(Regex("\\s+"), " ")
        .replace(Regex("([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])\\s+"), "$1")
        .replace(Regex("\\s+([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])"), "$1")

    fun appendDeduplicated(draftId: String, paragraphs: List<String>): DraftAppendResult {
        val key = draftId.trim().ifBlank { "default" }
        val list = store.getOrPut(key) { ArrayList() }
        val longSet = seenLong.getOrPut(key) { HashSet() }

        val recentStart = (list.size - 40).coerceAtLeast(0)
        val recentNorms = HashSet<String>(64)
        for (i in recentStart until list.size) {
            recentNorms.add(normalizeKey(list[i]))
        }

        var addedParagraphs = 0
        var addedChars = 0
        for (raw in paragraphs) {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) continue
            val norm = normalizeKey(cleaned)
            if (norm.isEmpty()) continue
            if (norm in recentNorms) continue
            if (norm.length >= 12 && norm in longSet) continue

            list.add(cleaned)
            recentNorms.add(norm)
            if (norm.length >= 12) longSet.add(norm)
            addedParagraphs++
            addedChars += cleaned.length
        }

        val totalChars = list.sumOf { it.length }
        val tailJoined = if (list.size <= 2) {
            list.joinToString("\n")
        } else {
            "${list[list.size - 2]}\n${list[list.size - 1]}"
        }
        val tailPreview = if (tailJoined.length > 240) "..." + tailJoined.takeLast(237) else tailJoined

        return DraftAppendResult(
            draftId = key,
            addedParagraphs = addedParagraphs,
            addedChars = addedChars,
            totalParagraphs = list.size,
            totalChars = totalChars,
            tailPreview = tailPreview,
        )
    }

    fun readText(draftId: String): String {
        val key = draftId.trim().ifBlank { "default" }
        return store[key]?.joinToString("\n\n").orEmpty()
    }

    fun getStats(draftId: String): Pair<Int, Int> {
        val key = draftId.trim().ifBlank { "default" }
        val list = store[key] ?: return 0 to 0
        return list.size to list.sumOf { it.length }
    }

    fun listSummaries(): List<String> = store.entries.map { (k, v) ->
        "$k: ${v.size}段 / ${v.sumOf { p -> p.length }}字"
    }
}

/**
 * Evaluates every tool execution outcome using screen hashes and package transitions
 * instead of brittle call-string repetition limits, producing actionable self-correction prompts.
 */
class StepOutcomeTracker {
    var lastActionSig: String = ""
        private set
    var stagnationCount: Int = 0
        private set
    var consecutiveFailures: Int = 0
        private set

    private val uiTools = setOf(
        "swipe", "scroll_find_tap", "tap_element", "tap_xy",
        "find_and_tap", "input_text", "open_url", "open_app", "press_key",
    )

    private val headFailureRegex = Regex(
        "^(❌|HANDOFF:|滑动参数无效|无障碍未连接|未找到|未知工具|已按安全黑名单拒绝|用户拒绝或超时|快照已过期|缺少|请输入|无法|文档转换失败|文章梳理失败|网页抓取失败)|网页请求失败|HTTP\\s*(401|403|404|429|5\\d{2})|链接抓取失败|点击失败|输入失败|拉起失败|滑动手势注入失败",
    )
    private val blockedHttpRegex = Regex("HTTP\\s*(401|403|429)|403\\s*Forbidden|反爬", RegexOption.IGNORE_CASE)

    fun analyze(
        toolName: String,
        argsSig: String,
        resultText: String,
        beforeScreenHash: String,
        afterScreenHash: String,
        beforePkg: String,
        afterPkg: String,
        popupHints: List<String> = emptyList(),
    ): FeedbackDecision {
        val head = resultText.lineSequence().take(3).joinToString("\n").trim()
        val isErr = headFailureRegex.containsMatchIn(head)
        val isHttpBlocked = (toolName == "toolbox_parse_article" || toolName == "fetch_url_content") &&
            blockedHttpRegex.containsMatchIn(head)

        val popupLine = if (popupHints.isNotEmpty()) {
            "\n[⚡ 界面弹窗/折叠线索] 检测到可点击按钮：${popupHints.joinToString("、")}；若遮挡正文或正文被折叠，请先点击处理后再继续。"
        } else {
            ""
        }

        val decision: FeedbackDecision
        if (!isErr) {
            consecutiveFailures = 0
            if (toolName in uiTools) {
                val screenChanged = (afterPkg.isNotBlank() && beforePkg.isNotBlank() && afterPkg != beforePkg) ||
                    (afterScreenHash.isNotBlank() && afterScreenHash != beforeScreenHash) ||
                    beforeScreenHash.isBlank() ||
                    afterScreenHash.isBlank()
                if (screenChanged) {
                    stagnationCount = 0
                    val hint = if (popupHints.isNotEmpty()) "发现弹窗/展开按钮" else ""
                    val prompt = if (popupLine.isNotEmpty()) "\n[⚡ 自动反馈与纠偏]$popupLine" else ""
                    decision = FeedbackDecision(
                        ok = true,
                        progressed = true,
                        stagnationCount = 0,
                        consecutiveFailures = 0,
                        shouldPauseForUser = false,
                        feedbackHint = hint,
                        feedbackPrompt = prompt,
                    )
                } else {
                    stagnationCount++
                    val shouldPause = stagnationCount >= 6 || consecutiveFailures >= 6
                    val hint = if (toolName == "swipe" && stagnationCount >= 2) {
                        "滑动后画面无变化（可能已到底部或被遮挡）"
                    } else {
                        "操作后画面未变化"
                    }
                    val prompt = if (toolName == "swipe") {
                        "\n[⚡ 自动反馈与纠偏] 本次滑动后屏幕内容哈希未变化（连续 $stagnationCount 次）。若已采集到文章末尾，请直接调用 draft_save_md 保存 .md 文件并结束；若页面未加载或存在遮挡，请调用 read_screen 检查界面。$popupLine"
                    } else {
                        "\n[⚡ 自动反馈与纠偏] 执行 $toolName 后界面未发生变化（连续 $stagnationCount 次）。请调用 read_screen 检查是否出现意外弹窗、控件失效或需要更换目标，并在修正后重试。$popupLine"
                    }
                    decision = FeedbackDecision(
                        ok = true,
                        progressed = false,
                        stagnationCount = stagnationCount,
                        consecutiveFailures = consecutiveFailures,
                        shouldPauseForUser = shouldPause,
                        feedbackHint = hint,
                        feedbackPrompt = prompt,
                    )
                }
            } else {
                if (toolName == "read_screen_text" && head.contains("+0字")) {
                    stagnationCount++
                } else if (toolName != "wait" && toolName != "read_screen") {
                    stagnationCount = 0
                }
                val shouldPause = stagnationCount >= 6 || consecutiveFailures >= 6
                val hint = if (popupHints.isNotEmpty()) "发现弹窗/展开按钮" else ""
                val prompt = if (popupLine.isNotEmpty()) "\n[⚡ 自动反馈与纠偏]$popupLine" else ""
                decision = FeedbackDecision(
                    ok = true,
                    progressed = true,
                    stagnationCount = stagnationCount,
                    consecutiveFailures = 0,
                    shouldPauseForUser = shouldPause,
                    feedbackHint = hint,
                    feedbackPrompt = prompt,
                )
            }
        } else {
            consecutiveFailures++
            if (argsSig == lastActionSig || isHttpBlocked) {
                stagnationCount++
            }
            val shouldPause = stagnationCount >= 6 || consecutiveFailures >= 6
            val hint: String
            val prompt: String
            if (isHttpBlocked) {
                hint = "链接直抓受限(HTTP 403)，自动切换浏览器+逐屏采集策略"
                prompt = "\n[⚡ 自动反馈与纠偏] 直接 HTTP 请求被目标网站拦截（禁止重试同一个被拦接口）。请立即调用 update_plan 调整计划：" +
                    "1) 调用 open_url 在手机浏览器或对应 App 中打开该链接；" +
                    "2) 用 read_screen 检查画面，若弹出无害广告/展开全文按钮则点关闭/展开（若遇人机验证或密码登录必须停止交还用户）；" +
                    "3) 交替调用 read_screen_text(appendToDraft=\"article\") 与 swipe(direction=\"up\") 逐屏无损抓取全部正文；" +
                    "4) 滑到底部后调用 draft_save_md 保存为完整 .md 文件。$popupLine"
            } else {
                hint = "步骤未成功（第 $consecutiveFailures 次），已注入诊断反馈"
                prompt = "\n[⚡ 自动反馈与纠偏] 上一步 $toolName 未成功（连续失败 $consecutiveFailures 次）。请勿原地重复相同参数：请先调用 read_screen 检查当前窗口、意外弹窗、错误提示或页面是否已跳转，更新计划后改用替代操作方式。$popupLine"
            }
            decision = FeedbackDecision(
                ok = false,
                progressed = false,
                stagnationCount = stagnationCount,
                consecutiveFailures = consecutiveFailures,
                shouldPauseForUser = shouldPause,
                feedbackHint = hint,
                feedbackPrompt = prompt,
            )
        }

        lastActionSig = argsSig
        return decision
    }
}

object AgentLoopManager {

    private val benignInterruptLabels = listOf(
        "跳过", "关闭广告", "暂不更新", "暂不打开", "暂不", "稍后再说", "以后再说",
        "我知道了", "知道了", "展开阅读全文", "阅读全文", "查看全部", "继续浏览",
        "继续访问", "不感兴趣", "仅在使用中允许", "同意并继续", "关闭", "允许",
    )

    fun detectInterruptHints(items: List<Triple<Int, String, String>>): List<String> {
        val out = ArrayList<String>(6)
        val seen = HashSet<String>()
        for ((idx, text, desc) in items) {
            val raw = text.ifBlank { desc }.trim()
            if (raw.isEmpty() || raw.length > 14) continue
            val lower = raw.lowercase(Locale.US)
            val matched = benignInterruptLabels.any { lbl ->
                val l = lbl.lowercase(Locale.US)
                lower == l || (raw.length <= 10 && lower.contains(l))
            }
            if (matched) {
                val entry = "[$idx]「$raw」"
                if (seen.add(entry)) out.add(entry)
                if (out.size >= 6) break
            }
        }
        return out
    }

    fun buildCompactedWorkingState(
        goal: String,
        steps: List<PlanStep>,
        olderLogs: List<ExecutionLogEntry>,
        draftSummaries: List<String>,
        currentStepNum: Int,
    ): String = buildString {
        appendLine("[执行状态同步 · 当前第 $currentStepNum 步 · 计划模式运行中]")
        appendLine("总目标：$goal")
        if (steps.isNotEmpty()) {
            appendLine("执行计划清单：")
            for (s in steps) {
                val ico = when (s.status) {
                    "done" -> "✅"
                    "in_progress" -> "🔄"
                    "failed" -> "⚠️"
                    "skipped" -> "⏭️"
                    else -> "⏳"
                }
                val notePart = if (s.note.isNotBlank()) "（${s.note}）" else ""
                appendLine("  $ico ${s.id}. ${s.title}$notePart")
            }
        }
        if (draftSummaries.isNotEmpty()) {
            appendLine("长文草稿缓存（已自动去重保存）：${draftSummaries.joinToString(" | ")}")
        }
        if (olderLogs.isNotEmpty()) {
            val tail = olderLogs.takeLast(35)
            appendLine("早期已折叠步骤（共 ${olderLogs.size} 步，仅列最近 ${tail.size} 步）：")
            for (e in tail) {
                val mark = if (e.ok) "✓" else "✗"
                val argStr = if (e.briefArgs.isNotBlank()) "(${e.briefArgs})" else ""
                appendLine("  - 第${e.stepNum}步 ${e.toolName}$argStr -> $mark ${e.briefResult}")
            }
        }
    }.trim()
}
