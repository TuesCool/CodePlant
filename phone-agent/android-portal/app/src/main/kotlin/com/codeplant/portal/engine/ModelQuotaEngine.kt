package com.codeplant.portal.engine

import java.util.Locale

/**
 * Pure-Kotlin computation & formatting helpers for real-time LLM quota and context window telemetry.
 * Green: usedPct <= 50% (remaining >= 50%)
 * Amber: usedPct in 51..80% (remaining 20..49%)
 * Red:   usedPct > 80% (remaining < 20%)
 */
object ModelQuotaEngine {

    data class UsageMetric(
        val total: Long,
        val used: Long,
        val remaining: Long,
        val usedPct: Int,
        val remainingPct: Int,
        val level: String,
    )

    fun inferContextWindowTokens(modelId: String): Long {
        val m = modelId.trim().lowercase(Locale.US)
        return when {
            m.isBlank() -> 128_000L
            m.contains("gemini-2.5") || m.contains("gemini-3") || m.contains("gemini-flash") || m.contains("gemini-pro") -> 1_000_000L
            m.contains("claude") -> 200_000L
            m.contains("gpt-5") || m.contains("gpt-4.1") || m.contains("gpt-6") -> 256_000L
            m.contains("o3") || m.contains("o4") -> 200_000L
            m.contains("qwen-long") -> 1_000_000L
            m.contains("glm-4-long") -> 1_000_000L
            m.contains("glm") || m.contains("deepseek") || m.contains("qwen") || m.contains("gpt-4") -> 128_000L
            else -> 128_000L
        }
    }

    fun defaultQuotaTokens(providerId: String): Long {
        val p = providerId.trim().lowercase(Locale.US)
        return when (p) {
            "bigmodel-free", "modelscope-free" -> 1_000_000L
            else -> 1_000_000L
        }
    }

    fun computeUsageMetrics(total: Long, used: Long): UsageMetric {
        val safeTotal = total.coerceAtLeast(1L)
        val safeUsed = used.coerceAtLeast(0L)
        val clampedUsed = safeUsed.coerceAtMost(safeTotal)
        val rem = (safeTotal - clampedUsed).coerceAtLeast(0L)
        val usedPct = ((clampedUsed * 100L) / safeTotal).toInt().coerceIn(0, 100)
        val remPct = (100 - usedPct).coerceIn(0, 100)
        val level = when {
            usedPct <= 50 -> "green"
            usedPct <= 80 -> "amber"
            else -> "red"
        }
        return UsageMetric(
            total = safeTotal,
            used = safeUsed,
            remaining = rem,
            usedPct = usedPct,
            remainingPct = remPct,
            level = level,
        )
    }

    fun formatCompactCount(value: Long): String {
        val v = value.coerceAtLeast(0L)
        return when {
            v >= 1_000_000L -> {
                val m = v / 1_000_000.0
                if (m >= 10.0) "${m.toLong()}M" else String.format(Locale.US, "%.1fM", m)
            }
            v >= 10_000L -> "${v / 1_000L}k"
            v >= 1_000L -> String.format(Locale.US, "%.1fk", v / 1_000.0).replace(".0k", "k")
            else -> v.toString()
        }
    }

    fun estimateTokens(text: String): Int {
        if (text.isBlank()) return 0
        // Conservative mixed CJK + ASCII heuristic (~2 chars/token)
        return (text.length / 2).coerceAtLeast(1)
    }
}
