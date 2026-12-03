package com.codeplant.portal.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class RoomExpiryEngineTest {

    @Test
    fun sevenDayFoodTriggersHalfwayThenPrevDay() {
        val buy = "2026-12-01"
        // Day 2: safe, no trigger
        val day2 = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = buy,
            shelfLifeDays = 7,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = false,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 3),
        )
        assertEquals("2026-12-08", day2.effectiveExpiresAt)
        assertEquals("2026-12-04", day2.halfRemindDate)
        assertEquals("2026-12-07", day2.prevDayRemindDate)
        assertEquals(RoomExpiryEngine.AlertStage.SAFE, day2.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.NONE, day2.dueTrigger)

        // Day 3 (2026-12-04): halfway point reached!
        val day3 = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = buy,
            shelfLifeDays = 7,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = false,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 4),
        )
        assertEquals(RoomExpiryEngine.AlertStage.HALF, day3.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.HALF, day3.dueTrigger)

        // Already half-reminded on day 4 -> no duplicate halfway push
        val day4 = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = buy,
            shelfLifeDays = 7,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = true,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 5),
        )
        assertEquals(RoomExpiryEngine.AlertStage.HALF, day4.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.NONE, day4.dueTrigger)

        // Day 6 (2026-12-07): 1 day before expiry -> triggers PREV_DAY!
        val day6 = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = buy,
            shelfLifeDays = 7,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = true,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 7),
        )
        assertEquals(RoomExpiryEngine.AlertStage.PREV_DAY, day6.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.PREV_DAY, day6.dueTrigger)
        assertEquals(1, day6.remainingDays)
    }

    @Test
    fun shortTwoDayFoodDeduplicatesToPrevDay() {
        val res = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = "2026-12-01",
            shelfLifeDays = 2,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = false,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 2),
        )
        assertEquals("2026-12-03", res.effectiveExpiresAt)
        assertEquals(RoomExpiryEngine.AlertStage.PREV_DAY, res.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.PREV_DAY, res.dueTrigger)
    }

    @Test
    fun explicitExpiryDateWorksWithoutShelfLifeDays() {
        val res = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = "2026-12-01",
            shelfLifeDays = 0,
            expiresAt = "2026-12-21",
            remindEnabled = true,
            halfReminded = false,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 11),
        )
        assertEquals("2026-12-21", res.effectiveExpiresAt)
        assertEquals("2026-12-11", res.halfRemindDate)
        assertEquals("2026-12-20", res.prevDayRemindDate)
        assertEquals(RoomExpiryEngine.AlertStage.HALF, res.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.HALF, res.dueTrigger)
    }

    @Test
    fun consumedItemNeverTriggersReminder() {
        val res = RoomExpiryEngine.evaluate(
            status = "consumed",
            purchasedAt = "2026-12-01",
            shelfLifeDays = 3,
            expiresAt = "2026-12-04",
            remindEnabled = true,
            halfReminded = false,
            prevDayReminded = false,
            today = LocalDate.of(2026, 12, 3),
        )
        assertEquals(RoomExpiryEngine.AlertStage.NONE, res.stage)
        assertEquals(RoomExpiryEngine.TriggerKind.NONE, res.dueTrigger)
        assertNull(res.remainingDays)
    }

    @Test
    fun expiredItemShowsExpiredStageWithoutSpamming() {
        val res = RoomExpiryEngine.evaluate(
            status = "in_use",
            purchasedAt = "2026-12-01",
            shelfLifeDays = 3,
            expiresAt = "",
            remindEnabled = true,
            halfReminded = true,
            prevDayReminded = true,
            today = LocalDate.of(2026, 12, 6),
        )
        assertEquals(RoomExpiryEngine.AlertStage.EXPIRED, res.stage)
        assertEquals(-2, res.remainingDays)
        assertEquals(RoomExpiryEngine.TriggerKind.NONE, res.dueTrigger)
    }
}
