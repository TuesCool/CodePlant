package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class GrowthScoreEngineTest {

    @Test
    fun zeroStateIsLevelOneStarter() {
        val snap = GrowthScoreEngine.compute(
            doneTasks = 0,
            jPlanCompleted = 0,
            kbItems = 0,
            focusMinutes = 0,
            focusSessions = 0,
            todayFocusMinutes = 0,
            activeDatesIso = emptyList(),
            today = LocalDate.of(2026, 12, 20),
        )
        assertEquals(0, snap.xp)
        assertEquals(1, snap.level)
        assertEquals("微启动新芽", snap.rankTitle)
        assertEquals(0, snap.currentLevelBaseXp)
        assertEquals(150, snap.nextLevelXp)
        assertEquals(0, snap.progressPct)
        assertEquals(0, snap.streakDays)
    }

    @Test
    fun weightsAndThresholdsAdvanceLevelAccurately() {
        // 4*25 + 1*80 + 10*12 + 25*2 + 2*15 = 100 + 80 + 120 + 50 + 30 = 380 XP
        // Lv.2 = 150, Lv.3 = 420 -> Lv.2, (380-150)/(420-150) = 230/270 = 85%
        val snap = GrowthScoreEngine.compute(
            doneTasks = 4,
            jPlanCompleted = 1,
            kbItems = 10,
            focusMinutes = 25,
            focusSessions = 2,
            todayFocusMinutes = 25,
            activeDatesIso = listOf("2026-12-20"),
            today = LocalDate.of(2026, 12, 20),
        )
        assertEquals(380, snap.xp)
        assertEquals(2, snap.level)
        assertEquals("微启动新芽", snap.rankTitle)
        assertEquals(150, snap.currentLevelBaseXp)
        assertEquals(420, snap.nextLevelXp)
        assertEquals(85, snap.progressPct)
    }

    @Test
    fun maxLevelCapsAtTwentyWithFullProgress() {
        val snap = GrowthScoreEngine.compute(
            doneTasks = 1000,
            jPlanCompleted = 200,
            kbItems = 500,
            focusMinutes = 5000,
            focusSessions = 100,
            todayFocusMinutes = 90,
            activeDatesIso = listOf("2026-12-20"),
            today = LocalDate.of(2026, 12, 20),
        )
        assertEquals(20, snap.level)
        assertEquals("长期主义大师", snap.rankTitle)
        assertEquals(100, snap.progressPct)
        assertEquals(snap.currentLevelBaseXp, snap.nextLevelXp)
    }

    @Test
    fun streakCountsTodayAndYesterdayGrace() {
        val today = LocalDate.of(2026, 12, 20)
        assertEquals(
            4,
            GrowthScoreEngine.computeStreakDays(
                listOf("2026-12-20", "2026-12-19", "2026-12-18", "2026-12-17", "2026-12-15", "bad-date"),
                today,
            ),
        )
        // Yesterday still keeps streak alive until today ends
        assertEquals(
            3,
            GrowthScoreEngine.computeStreakDays(
                listOf("2026-12-19", "2026-12-18", "2026-12-17"),
                today,
            ),
        )
    }

    @Test
    fun streakBreaksAfterMissedDay() {
        val today = LocalDate.of(2026, 12, 20)
        assertEquals(
            0,
            GrowthScoreEngine.computeStreakDays(
                listOf("2026-12-18", "2026-12-17", "2026-12-16"),
                today,
            ),
        )
    }
}
