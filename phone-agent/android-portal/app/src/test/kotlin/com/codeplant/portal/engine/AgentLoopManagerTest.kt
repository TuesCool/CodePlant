package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopManagerTest {

    @Test
    fun draftBufferDeduplicatesOverlappingScrollParagraphsLosslessly() {
        val buf = ArticleDraftBuffer()
        val r1 = buf.appendDeduplicated(
            "zhihu",
            listOf(
                "第一段：知乎文章开头介绍如何系统搭建个人知识库，避免碎片化。",
                "第二段：核心原则是采集后立即结构化归档，并保留原始出处链接。",
                "短句",
            ),
        )
        assertEquals(3, r1.addedParagraphs)
        assertEquals(3, r1.totalParagraphs)

        // Simulate scrolling down with overlap on second paragraph + whitespace variation
        val r2 = buf.appendDeduplicated(
            "zhihu",
            listOf(
                "第二段：核心原则是采集后立即结构化归档，  并保留原始出处链接。",
                "短句", // within last 40 window, also deduplicated
                "第三段：实践表明多屏滑动自动去重可以完整抓取上万字长文而不漏段。",
            ),
        )
        assertEquals(1, r2.addedParagraphs)
        assertEquals(4, r2.totalParagraphs)

        val full = buf.readText("zhihu")
        assertTrue(full.contains("第一段"))
        assertTrue(full.contains("第二段"))
        assertTrue(full.contains("第三段"))
        assertEquals(1, buf.listSummaries().size)
    }

    @Test
    fun trackerAllowsTwentyFiveLongScrollSwipesWhenScreenChanges() {
        val tracker = StepOutcomeTracker()
        for (i in 1..25) {
            val d = tracker.analyze(
                toolName = "swipe",
                argsSig = """swipe:{"direction":"up"}""",
                resultText = "✅ 已执行向上滑动 (600,1900)->(600,600) 320ms",
                beforeScreenHash = "zhihu|20|hash_$i",
                afterScreenHash = "zhihu|20|hash_${i + 1}",
                beforePkg = "com.zhihu.android",
                afterPkg = "com.zhihu.android",
            )
            assertTrue(d.ok)
            assertTrue(d.progressed)
            assertEquals(0, d.stagnationCount)
            assertFalse(d.shouldPauseForUser)
        }
    }

    @Test
    fun trackerDetectsHttp403AndProvidesBrowserPivotFeedback() {
        val tracker = StepOutcomeTracker()
        val d = tracker.analyze(
            toolName = "toolbox_parse_article",
            argsSig = """toolbox_parse_article:{"url":"https://www.zhihu.com/question/555285610"}""",
            resultText = "网页请求失败 HTTP 403（目标站点限制直接抓取）",
            beforeScreenHash = "",
            afterScreenHash = "",
            beforePkg = "",
            afterPkg = "",
        )
        assertFalse(d.ok)
        assertFalse(d.shouldPauseForUser)
        assertTrue(d.feedbackPrompt.contains("open_url"))
        assertTrue(d.feedbackPrompt.contains("read_screen_text"))
        assertTrue(d.feedbackPrompt.contains("draft_save_md"))
    }

    @Test
    fun trackerDetectsEndOfPageStagnationAndPausesOnlyAtSix() {
        val tracker = StepOutcomeTracker()
        for (i in 1..5) {
            val d = tracker.analyze(
                toolName = "swipe",
                argsSig = """swipe:{"direction":"up"}""",
                resultText = "✅ 已执行向上滑动",
                beforeScreenHash = "zhihu|same_end",
                afterScreenHash = "zhihu|same_end",
                beforePkg = "com.zhihu.android",
                afterPkg = "com.zhihu.android",
            )
            assertEquals(i, d.stagnationCount)
            assertFalse(d.shouldPauseForUser)
            if (i >= 2) {
                assertTrue(d.feedbackPrompt.contains("draft_save_md"))
            }
        }
        val d6 = tracker.analyze(
            toolName = "swipe",
            argsSig = """swipe:{"direction":"up"}""",
            resultText = "✅ 已执行向上滑动",
            beforeScreenHash = "zhihu|same_end",
            afterScreenHash = "zhihu|same_end",
            beforePkg = "com.zhihu.android",
            afterPkg = "com.zhihu.android",
        )
        assertEquals(6, d6.stagnationCount)
        assertTrue(d6.shouldPauseForUser)
    }

    @Test
    fun detectInterruptHintsCatchesShortPopupsAndIgnoresLongArticleSentences() {
        val hints = AgentLoopManager.detectInterruptHints(
            listOf(
                Triple(1, "知乎作者长文正文讨论如何关闭广告商业化变现的深度研究", ""),
                Triple(2, "跳过", ""),
                Triple(3, "", "展开阅读全文"),
                Triple(4, "暂不更新", ""),
            ),
        )
        assertEquals(3, hints.size)
        assertTrue(hints.any { it.contains("[2]「跳过」") })
        assertTrue(hints.any { it.contains("[3]「展开阅读全文」") })
        assertTrue(hints.any { it.contains("[4]「暂不更新」") })
    }

    @Test
    fun compactedWorkingStateFormatsPlanLedgerAndDrafts() {
        val txt = AgentLoopManager.buildCompactedWorkingState(
            goal = "抓取知乎文章生成 Markdown",
            steps = listOf(
                PlanStep(1, "切换浏览器打开链接", "done"),
                PlanStep(2, "逐屏抓取全文到草稿", "in_progress", "已抓取 12 屏"),
                PlanStep(3, "保存为 .md 文件", "pending"),
            ),
            olderLogs = listOf(
                ExecutionLogEntry(1, "toolbox_parse_article", "zhihu", false, "HTTP 403"),
                ExecutionLogEntry(2, "open_url", "zhihu", true, "已打开浏览器"),
            ),
            draftSummaries = listOf("zhihu: 18段 / 3200字"),
            currentStepNum = 10,
        )
        assertTrue(txt.contains("第 10 步"))
        assertTrue(txt.contains("✅ 1. 切换浏览器打开链接"))
        assertTrue(txt.contains("🔄 2. 逐屏抓取全文到草稿（已抓取 12 屏）"))
        assertTrue(txt.contains("zhihu: 18段 / 3200字"))
        assertTrue(txt.contains("第1步 toolbox_parse_article(zhihu) -> ✗ HTTP 403"))
    }
}
