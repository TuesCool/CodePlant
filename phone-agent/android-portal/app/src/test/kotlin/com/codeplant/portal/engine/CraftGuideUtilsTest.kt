package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CraftGuideUtilsTest {

    @Test
    fun sanitizeCraftLinkUrl_handlesSafeAndDangerousInputs() {
        assertEquals("https://www.meishichina.com/", CraftGuideUtils.sanitizeCraftLinkUrl("https://www.meishichina.com/"))
        assertEquals("http://dg.cnsoc.org/", CraftGuideUtils.sanitizeCraftLinkUrl("http://dg.cnsoc.org/"))
        assertEquals("https://cook.yunyoujun.cn", CraftGuideUtils.sanitizeCraftLinkUrl("cook.yunyoujun.cn"))
        assertEquals("", CraftGuideUtils.sanitizeCraftLinkUrl("javascript:alert(1)"))
        assertEquals("", CraftGuideUtils.sanitizeCraftLinkUrl("DATA:text/html,<script>"))
        assertEquals("", CraftGuideUtils.sanitizeCraftLinkUrl("file:///etc/passwd"))
        val bing = CraftGuideUtils.sanitizeCraftLinkUrl("PCB 沉金 工艺")
        assertTrue(bing.startsWith("https://cn.bing.com/search?q="))
    }

    @Test
    fun evaluateMealBalance_scoresBalancedAndUnbalancedPlates() {
        val full = CraftGuideUtils.evaluateMealBalance(
            hasStaple = true,
            proteinCount = 1,
            vegCount = 2,
            hasDarkOrLeafyVeg = true,
            hasFungiOrRoot = true,
        )
        assertEquals(100, full.scorePct)
        assertTrue(full.missingTips.isEmpty())

        val lacking = CraftGuideUtils.evaluateMealBalance(
            hasStaple = true,
            proteinCount = 0,
            vegCount = 0,
            hasDarkOrLeafyVeg = false,
            hasFungiOrRoot = false,
        )
        assertEquals(40, lacking.scorePct)
        assertTrue(lacking.missingTips.size >= 3)
    }
}
