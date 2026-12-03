package com.codeplant.portal.engine

import java.net.URLEncoder

/**
 * Pure-Kotlin helper for MISC Craft Guide & Cooking/PCB Process workflows (v1.6.2).
 * Handles safe URL sanitization for extensible tag links and balanced meal combo planning.
 */
object CraftGuideUtils {

    /**
     * Normalizes user-entered URLs or search keywords into safe http/https URLs for the
     * built-in Bing browser. Rejects dangerous schemes (javascript:, data:, file:, etc.).
     */
    fun sanitizeCraftLinkUrl(raw: String?): String {
        val trimmed = raw.orEmpty().trim()
        if (trimmed.isBlank()) return ""
        val lower = trimmed.lowercase()
        if (lower.startsWith("javascript:") ||
            lower.startsWith("data:") ||
            lower.startsWith("vbscript:") ||
            lower.startsWith("file:")
        ) {
            return ""
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return trimmed
        }
        if (!trimmed.contains(" ") && trimmed.contains(".")) {
            return "https://$trimmed"
        }
        val q = URLEncoder.encode(trimmed, "UTF-8")
        return "https://cn.bing.com/search?q=$q"
    }

    /**
     * Evaluates dietary plate balance across staple, protein, dark/leafy vegetables,
     * and fungi/roots based on Chinese Dietary Guidelines (2022) & 211 Healthy Plate.
     */
    data class MealBalanceResult(
        val scorePct: Int,
        val summary: String,
        val missingTips: List<String>,
    )

    fun evaluateMealBalance(
        hasStaple: Boolean,
        proteinCount: Int,
        vegCount: Int,
        hasDarkOrLeafyVeg: Boolean,
        hasFungiOrRoot: Boolean,
    ): MealBalanceResult {
        var score = 20
        val tips = mutableListOf<String>()
        if (hasStaple) score += 20 else tips.add("建议配 1 拳主食（米饭/杂粮/面食/薯类）稳住血糖与饱腹感")
        if (proteinCount > 0) score += 25 else tips.add("建议补 1 掌优质蛋白（肉/鱼虾/蛋/豆腐豆干）")
        if (vegCount > 0) score += 15 else tips.add("建议加至少 1 样新鲜蔬菜凑足 211 餐盘一半体积")
        if (hasDarkOrLeafyVeg) score += 10 else tips.add("深色绿叶菜不足（膳食指南建议每日蔬菜中深色占一半）")
        if (hasFungiOrRoot) score += 10 else tips.add("可顺手搭少许菌菇/根茎类，丰富膳食纤维与矿物质")
        val clamped = score.coerceIn(0, 100)
        val summary = when {
            clamped >= 90 -> "🟢 营养高度均衡（符合 211 健康餐盘与膳食指南）"
            clamped >= 70 -> "🟡 搭配较好，微调一处配菜即达满分"
            else -> "🟠 营养结构偏单一，建议按下方提示补齐"
        }
        return MealBalanceResult(clamped, summary, tips)
    }
}
