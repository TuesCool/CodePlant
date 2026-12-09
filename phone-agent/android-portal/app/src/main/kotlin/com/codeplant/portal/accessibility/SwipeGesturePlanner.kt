package com.codeplant.portal.accessibility

import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Pixel waypoint along a swipe gesture path. */
data class SwipePoint(val x: Float, val y: Float)

/** Validated, pixel-space swipe trajectory plan ready for Accessibility dispatchGesture. */
data class SwipePlan(
    val ok: Boolean,
    val waypoints: List<SwipePoint> = emptyList(),
    val durationMs: Long = 320L,
    val repeat: Int = 1,
    val pauseBetweenMs: Long = 220L,
    val summary: String = "",
    val error: String = "",
)

/**
 * Pure-Kotlin planner converting directional shortcuts, explicit 2-point coordinates,
 * or multi-point free trajectories into clamped pixel waypoints.
 */
object SwipeGesturePlanner {

    fun plan(
        screenWidth: Int,
        screenHeight: Int,
        direction: String? = null,
        distance: Double? = null,
        anchorX: Double? = null,
        anchorY: Double? = null,
        startX: Double? = null,
        startY: Double? = null,
        endX: Double? = null,
        endY: Double? = null,
        points: List<Pair<Double, Double>>? = null,
        coordSpace: String = "norm",
        durationMs: Long = 320L,
        repeat: Int = 1,
        pauseBetweenMs: Long = 220L,
    ): SwipePlan {
        val w = screenWidth.coerceAtLeast(100)
        val h = screenHeight.coerceAtLeast(100)
        val maxX = (w - 1).toFloat()
        val maxY = (h - 1).toFloat()
        val isPx = coordSpace.trim().equals("px", ignoreCase = true)

        fun toPixel(vx: Double, vy: Double, rawPx: Boolean): SwipePoint {
            val safeX = if (vx.isFinite()) vx else w * 0.5
            val safeY = if (vy.isFinite()) vy else h * 0.5
            val px = if (rawPx) safeX.toFloat() else ((safeX.coerceIn(0.0, 1000.0) / 1000.0) * w).toFloat()
            val py = if (rawPx) safeY.toFloat() else ((safeY.coerceIn(0.0, 1000.0) / 1000.0) * h).toFloat()
            return SwipePoint(
                x = px.coerceIn(1f, maxX),
                y = py.coerceIn(1f, maxY),
            )
        }

        val safeDuration = durationMs.coerceIn(60L, 3_500L)
        val safeRepeat = repeat.coerceIn(1, 5)
        val safePause = pauseBetweenMs.coerceIn(80L, 2_000L)
        val repeatSuffix = if (safeRepeat > 1) " x$safeRepeat" else ""

        val waypoints: List<SwipePoint>
        val descPrefix: String

        if (!points.isNullOrEmpty()) {
            val deduped = mutableListOf<SwipePoint>()
            for ((vx, vy) in points.take(32)) {
                val pt = toPixel(vx, vy, isPx)
                val last = deduped.lastOrNull()
                if (last == null || hypot(pt.x - last.x, pt.y - last.y) >= 1.5f) {
                    deduped.add(pt)
                }
            }
            if (deduped.size < 2) {
                return SwipePlan(ok = false, error = "轨迹 points 至少需要 2 个不同的坐标点")
            }
            waypoints = deduped
            descPrefix = "自由轨迹滑动 (${waypoints.size}点, ${safeDuration}ms)"
        } else if (startX != null && startY != null && endX != null && endY != null) {
            val p0 = toPixel(startX, startY, isPx)
            val p1 = toPixel(endX, endY, isPx)
            waypoints = listOf(p0, p1)
            descPrefix = "自由滑动 (${p0.x.roundToInt()},${p0.y.roundToInt()})->(${p1.x.roundToInt()},${p1.y.roundToInt()}) ${safeDuration}ms"
        } else if (!direction.isNullOrBlank()) {
            val normDir = when (direction.trim().lowercase(Locale.US)) {
                "up", "上", "上滑", "向上" -> "up"
                "down", "下", "下滑", "向下" -> "down"
                "left", "左", "左滑", "向左" -> "left"
                "right", "右", "右滑", "向右" -> "right"
                else -> return SwipePlan(
                    ok = false,
                    error = "不支持的滑动方向「$direction」，请使用 up/down/left/right 或传入具体坐标",
                )
            }
            val dist = (distance ?: 0.50).coerceIn(0.12, 0.86)
            val ax = (anchorX ?: 500.0).coerceIn(100.0, 900.0)
            val ay = (anchorY ?: 500.0).coerceIn(100.0, 900.0)
            val half = dist * 500.0

            val (sx, sy, ex, ey, dirLabel) = when (normDir) {
                "up" -> DirCoords(ax, (ay + half).coerceIn(50.0, 950.0), ax, (ay - half).coerceIn(50.0, 950.0), "向上滑动")
                "down" -> DirCoords(ax, (ay - half).coerceIn(50.0, 950.0), ax, (ay + half).coerceIn(50.0, 950.0), "向下滑动")
                "left" -> DirCoords((ax + half).coerceIn(50.0, 950.0), ay, (ax - half).coerceIn(50.0, 950.0), ay, "向左滑动")
                else -> DirCoords((ax - half).coerceIn(50.0, 950.0), ay, (ax + half).coerceIn(50.0, 950.0), ay, "向右滑动")
            }
            val p0 = toPixel(sx, sy, rawPx = false)
            val p1 = toPixel(ex, ey, rawPx = false)
            waypoints = listOf(p0, p1)
            descPrefix = "$dirLabel (${p0.x.roundToInt()},${p0.y.roundToInt()})->(${p1.x.roundToInt()},${p1.y.roundToInt()}) ${safeDuration}ms"
        } else {
            return SwipePlan(
                ok = false,
                error = "请提供滑动方向 direction(up/down/left/right)、起止坐标 (startX,startY,endX,endY) 或多点轨迹 points",
            )
        }

        var totalLen = 0f
        for (i in 1 until waypoints.size) {
            totalLen += hypot(waypoints[i].x - waypoints[i - 1].x, waypoints[i].y - waypoints[i - 1].y)
        }
        if (totalLen < 4f) {
            return SwipePlan(ok = false, error = "滑动轨迹总长度过短（<4px），请提供不同的起止坐标")
        }

        return SwipePlan(
            ok = true,
            waypoints = waypoints,
            durationMs = safeDuration,
            repeat = safeRepeat,
            pauseBetweenMs = safePause,
            summary = descPrefix + repeatSuffix,
        )
    }

    private data class DirCoords(
        val sx: Double,
        val sy: Double,
        val ex: Double,
        val ey: Double,
        val label: String,
    )
}
