package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelQuotaEngineTest {

    @Test
    fun inferContextWindowTokens_recognizesModelFamilies() {
        assertEquals(1_000_000L, ModelQuotaEngine.inferContextWindowTokens("gemini-2.5-flash"))
        assertEquals(200_000L, ModelQuotaEngine.inferContextWindowTokens("claude-sonnet-4-5"))
        assertEquals(256_000L, ModelQuotaEngine.inferContextWindowTokens("gpt-5"))
        assertEquals(128_000L, ModelQuotaEngine.inferContextWindowTokens("deepseek-chat"))
        assertEquals(128_000L, ModelQuotaEngine.inferContextWindowTokens("glm-4.5"))
    }

    @Test
    fun computeUsageMetrics_thresholdColorsGreenAmberRed() {
        val g0 = ModelQuotaEngine.computeUsageMetrics(1000L, 0L)
        assertEquals("green", g0.level)
        assertEquals(100, g0.remainingPct)
        assertEquals(0, g0.usedPct)

        val g50 = ModelQuotaEngine.computeUsageMetrics(1000L, 500L)
        assertEquals("green", g50.level)
        assertEquals(50, g50.remainingPct)

        val a51 = ModelQuotaEngine.computeUsageMetrics(1000L, 510L)
        assertEquals("amber", a51.level)
        assertEquals(49, a51.remainingPct)

        val a80 = ModelQuotaEngine.computeUsageMetrics(1000L, 800L)
        assertEquals("amber", a80.level)
        assertEquals(20, a80.remainingPct)

        val r81 = ModelQuotaEngine.computeUsageMetrics(1000L, 810L)
        assertEquals("red", r81.level)
        assertEquals(19, r81.remainingPct)

        val over = ModelQuotaEngine.computeUsageMetrics(1000L, 1500L)
        assertEquals("red", over.level)
        assertEquals(0L, over.remaining)
        assertEquals(0, over.remainingPct)
    }

    @Test
    fun formatCompactCount_formatsTokensCleanly() {
        assertEquals("1.0M", ModelQuotaEngine.formatCompactCount(1_000_000L))
        assertEquals("12M", ModelQuotaEngine.formatCompactCount(12_000_000L))
        assertEquals("128k", ModelQuotaEngine.formatCompactCount(128_000L))
        assertEquals("1.5k", ModelQuotaEngine.formatCompactCount(1_500L))
        assertEquals("950", ModelQuotaEngine.formatCompactCount(950L))
    }
}
