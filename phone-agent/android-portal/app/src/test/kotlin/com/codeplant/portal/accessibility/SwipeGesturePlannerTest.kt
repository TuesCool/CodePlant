package com.codeplant.portal.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeGesturePlannerTest {

    private val w = 1200
    private val h = 2670

    @Test
    fun directionalShortcutsMoveFingerInExpectedAxis() {
        val up = SwipeGesturePlanner.plan(w, h, direction = "up")
        assertTrue(up.ok)
        assertEquals(2, up.waypoints.size)
        // Swiping up moves finger bottom -> top (y decreases)
        assertTrue(up.waypoints[0].y > up.waypoints[1].y)
        assertEquals(600f, up.waypoints[0].x, 0.5f)
        assertTrue(up.summary.startsWith("向上滑动"))

        val down = SwipeGesturePlanner.plan(w, h, direction = "down", distance = 0.6, anchorY = 400.0)
        assertTrue(down.ok)
        assertTrue(down.waypoints[0].y < down.waypoints[1].y)

        val left = SwipeGesturePlanner.plan(w, h, direction = "left")
        assertTrue(left.ok)
        assertTrue(left.waypoints[0].x > left.waypoints[1].x)

        val right = SwipeGesturePlanner.plan(w, h, direction = "右", anchorX = 300.0)
        assertTrue(right.ok)
        assertTrue(right.waypoints[0].x < right.waypoints[1].x)

        val cnUp = SwipeGesturePlanner.plan(w, h, direction = "上滑", repeat = 2)
        assertTrue(cnUp.ok)
        assertEquals(2, cnUp.repeat)
        assertTrue(cnUp.summary.endsWith("x2"))
    }

    @Test
    fun explicitNormalizedCoordinatesConvertAndClampSafely() {
        val plan = SwipeGesturePlanner.plan(
            screenWidth = w,
            screenHeight = h,
            startX = -50.0,
            startY = 800.0,
            endX = 1500.0,
            endY = 200.0,
            coordSpace = "norm",
        )
        assertTrue(plan.ok)
        assertEquals(2, plan.waypoints.size)
        assertEquals(1f, plan.waypoints[0].x, 0.01f)
        assertEquals(1199f, plan.waypoints[1].x, 0.01f)
        assertEquals((800.0 / 1000.0 * h).toFloat(), plan.waypoints[0].y, 0.5f)
        assertEquals((200.0 / 1000.0 * h).toFloat(), plan.waypoints[1].y, 0.5f)
    }

    @Test
    fun rawPixelCoordSpaceIsSupported() {
        val plan = SwipeGesturePlanner.plan(
            screenWidth = w,
            screenHeight = h,
            startX = 320.0,
            startY = 1800.0,
            endX = 900.0,
            endY = 950.0,
            coordSpace = "px",
        )
        assertTrue(plan.ok)
        assertEquals(320f, plan.waypoints[0].x, 0.01f)
        assertEquals(1800f, plan.waypoints[0].y, 0.01f)
        assertEquals(900f, plan.waypoints[1].x, 0.01f)
        assertEquals(950f, plan.waypoints[1].y, 0.01f)
    }

    @Test
    fun multiPointFreeTrajectoryDeduplicatesAdjacentPoints() {
        val plan = SwipeGesturePlanner.plan(
            screenWidth = w,
            screenHeight = h,
            points = listOf(
                200.0 to 700.0,
                200.1 to 700.0, // near-duplicate should be skipped
                500.0 to 500.0,
                800.0 to 700.0,
                500.0 to 300.0,
            ),
            durationMs = 600L,
        )
        assertTrue(plan.ok)
        assertEquals(4, plan.waypoints.size)
        assertTrue(plan.summary.contains("4点"))
    }

    @Test
    fun validationRejectsBadInputsAndClampsTimingParams() {
        val empty = SwipeGesturePlanner.plan(w, h)
        assertFalse(empty.ok)

        val badDir = SwipeGesturePlanner.plan(w, h, direction = "diagonal")
        assertFalse(badDir.ok)

        val zeroLen = SwipeGesturePlanner.plan(w, h, startX = 500.0, startY = 500.0, endX = 500.0, endY = 500.0)
        assertFalse(zeroLen.ok)

        val singleDistinct = SwipeGesturePlanner.plan(w, h, points = listOf(100.0 to 100.0, 100.0 to 100.1))
        assertFalse(singleDistinct.ok)

        val clamped = SwipeGesturePlanner.plan(
            screenWidth = w,
            screenHeight = h,
            direction = "up",
            durationMs = 10L,
            repeat = 99,
            pauseBetweenMs = 5L,
        )
        assertTrue(clamped.ok)
        assertEquals(60L, clamped.durationMs)
        assertEquals(5, clamped.repeat)
        assertEquals(80L, clamped.pauseBetweenMs)
    }
}
