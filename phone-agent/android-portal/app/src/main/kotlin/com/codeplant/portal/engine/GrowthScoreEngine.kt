package com.codeplant.portal.engine

import java.time.LocalDate

/**
 * Pure-Kotlin progression & streak engine (zero Android / org.json dependencies for JUnit).
 * Turns real completed loops (Todos, J-Plans, Knowledge Base items, Focus Sprints)
 * into transparent XP, Lv.1..20 rank titles, and consecutive-day streaks.
 */
data class GrowthSnapshot(
    val xp: Int,
    val level: Int,
    val rankTitle: String,
    val currentLevelBaseXp: Int,
    val nextLevelXp: Int,
    val progressPct: Int,
    val streakDays: Int,
    val doneTasks: Int,
    val jPlanCompleted: Int,
    val kbItems: Int,
    val focusMinutes: Int,
    val focusSessions: Int,
    val todayFocusMinutes: Int,
)

object GrowthScoreEngine {
    const val MIN_LEVEL = 1
    const val MAX_LEVEL = 20

    const val XP_PER_DONE_TASK = 25
    const val XP_PER_JPLAN = 80
    const val XP_PER_KB_ITEM = 12
    const val XP_PER_FOCUS_MINUTE = 2
    const val XP_PER_FOCUS_SESSION = 15

    fun levelThreshold(level: Int): Int {
        val lv = level.coerceIn(MIN_LEVEL, MAX_LEVEL)
        if (lv <= 1) return 0
        val d = lv - 1
        return d * d * 60 + d * 90
    }

    fun rankTitleForLevel(level: Int): String {
        val lv = level.coerceIn(MIN_LEVEL, MAX_LEVEL)
        return when {
            lv <= 2 -> "微启动新芽"
            lv <= 5 -> "闭环学徒"
            lv <= 8 -> "节律工匠"
            lv <= 12 -> "系统架构师"
            lv <= 16 -> "秩序掌控者"
            else -> "长期主义大师"
        }
    }

    fun computeStreakDays(
        activeDatesIso: List<String>,
        today: LocalDate = LocalDate.now(),
    ): Int {
        val parsed = HashSet<LocalDate>()
        for (raw in activeDatesIso) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            runCatching { LocalDate.parse(s) }.getOrNull()?.let { parsed.add(it) }
        }
        val anchor = when {
            today in parsed -> today
            today.minusDays(1) in parsed -> today.minusDays(1)
            else -> return 0
        }
        var streak = 0
        var cursor = anchor
        while (cursor in parsed) {
            streak++
            cursor = cursor.minusDays(1)
        }
        return streak
    }

    fun compute(
        doneTasks: Int,
        jPlanCompleted: Int,
        kbItems: Int,
        focusMinutes: Int,
        focusSessions: Int,
        todayFocusMinutes: Int,
        activeDatesIso: List<String>,
        today: LocalDate = LocalDate.now(),
    ): GrowthSnapshot {
        val safeDone = doneTasks.coerceAtLeast(0)
        val safePlans = jPlanCompleted.coerceAtLeast(0)
        val safeKb = kbItems.coerceAtLeast(0)
        val safeFocusMin = focusMinutes.coerceAtLeast(0)
        val safeFocusSes = focusSessions.coerceAtLeast(0)
        val safeTodayMin = todayFocusMinutes.coerceAtLeast(0)

        val xp = safeDone * XP_PER_DONE_TASK +
            safePlans * XP_PER_JPLAN +
            safeKb * XP_PER_KB_ITEM +
            safeFocusMin * XP_PER_FOCUS_MINUTE +
            safeFocusSes * XP_PER_FOCUS_SESSION

        var level = MIN_LEVEL
        for (candidate in (MIN_LEVEL + 1)..MAX_LEVEL) {
            if (xp >= levelThreshold(candidate)) {
                level = candidate
            } else {
                break
            }
        }

        val base = levelThreshold(level)
        val next = if (level >= MAX_LEVEL) base else levelThreshold(level + 1)
        val progressPct = if (level >= MAX_LEVEL) {
            100
        } else {
            (((xp - base).toDouble() / (next - base).coerceAtLeast(1)) * 100.0)
                .toInt()
                .coerceIn(0, 100)
        }

        return GrowthSnapshot(
            xp = xp,
            level = level,
            rankTitle = rankTitleForLevel(level),
            currentLevelBaseXp = base,
            nextLevelXp = next,
            progressPct = progressPct,
            streakDays = computeStreakDays(activeDatesIso, today),
            doneTasks = safeDone,
            jPlanCompleted = safePlans,
            kbItems = safeKb,
            focusMinutes = safeFocusMin,
            focusSessions = safeFocusSes,
            todayFocusMinutes = safeTodayMin,
        )
    }
}
