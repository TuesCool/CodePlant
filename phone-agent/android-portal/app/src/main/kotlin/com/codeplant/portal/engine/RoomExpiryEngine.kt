package com.codeplant.portal.engine

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Pure Kotlin expiry calculation & dual-node reminder evaluator for Rental Room Inventory (v1.6.1).
 *
 * Dual reminder thresholds requested by user:
 * 1) Halfway point ("到期还有一半时间"): startDate + floor(totalDays / 2)
 * 2) Day before expiry ("到期前一天"): expireDate - 1 day
 */
object RoomExpiryEngine {

    private val ISO_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    enum class AlertStage(val code: String) {
        NONE("none"),
        SAFE("safe"),
        HALF("half"),
        PREV_DAY("prev_day"),
        DUE_TODAY("due_today"),
        EXPIRED("expired"),
    }

    enum class TriggerKind(val code: String) {
        NONE("none"),
        HALF("half"),
        PREV_DAY("prev_day"),
    }

    data class EvalResult(
        val effectiveExpiresAt: String,
        val halfRemindDate: String,
        val prevDayRemindDate: String,
        val totalDays: Int,
        val remainingDays: Int?,
        val stage: AlertStage,
        val label: String,
        val dueTrigger: TriggerKind,
    )

    fun parseDate(raw: String?): LocalDate? {
        val clean = raw?.trim().orEmpty().take(10)
        if (clean.length < 10) return null
        return runCatching { LocalDate.parse(clean, ISO_DATE) }.getOrNull()
    }

    fun evaluate(
        status: String,
        purchasedAt: String?,
        shelfLifeDays: Int,
        expiresAt: String?,
        remindEnabled: Boolean,
        halfReminded: Boolean,
        prevDayReminded: Boolean,
        today: LocalDate = LocalDate.now(),
    ): EvalResult {
        if (status == "consumed") {
            return EvalResult(
                effectiveExpiresAt = expiresAt?.trim().orEmpty(),
                halfRemindDate = "",
                prevDayRemindDate = "",
                totalDays = 0,
                remainingDays = null,
                stage = AlertStage.NONE,
                label = "⚪ 已消耗",
                dueTrigger = TriggerKind.NONE,
            )
        }

        val startDate = parseDate(purchasedAt)
        val explicitExpire = parseDate(expiresAt)
        val effectiveExpire = when {
            explicitExpire != null -> explicitExpire
            startDate != null && shelfLifeDays > 0 -> startDate.plusDays(shelfLifeDays.toLong())
            else -> null
        } ?: return EvalResult(
            effectiveExpiresAt = "",
            halfRemindDate = "",
            prevDayRemindDate = "",
            totalDays = 0,
            remainingDays = null,
            stage = AlertStage.NONE,
            label = "无限期",
            dueTrigger = TriggerKind.NONE,
        )

        val effectiveStart = startDate ?: if (shelfLifeDays > 0) {
            effectiveExpire.minusDays(shelfLifeDays.toLong())
        } else {
            today
        }
        val rawSpan = ChronoUnit.DAYS.between(effectiveStart, effectiveExpire).toInt()
        val totalDays = when {
            rawSpan > 0 -> rawSpan
            shelfLifeDays > 0 -> shelfLifeDays
            else -> 1
        }

        val halfOffset = (totalDays / 2).coerceAtLeast(1)
        val halfDate = effectiveStart.plusDays(halfOffset.toLong()).let { candidate ->
            if (candidate.isAfter(effectiveExpire.minusDays(1))) effectiveExpire.minusDays(1) else candidate
        }
        val prevDayDate = effectiveExpire.minusDays(1)
        val remaining = ChronoUnit.DAYS.between(today, effectiveExpire).toInt()

        val stage: AlertStage
        val label: String
        when {
            remaining < 0 -> {
                stage = AlertStage.EXPIRED
                label = "⚫ 已过期 ${-remaining} 天"
            }
            remaining == 0 -> {
                stage = AlertStage.DUE_TODAY
                label = "🔴 今天到期！"
            }
            remaining == 1 -> {
                stage = AlertStage.PREV_DAY
                label = "🟠 明天到期（前1天）"
            }
            !today.isBefore(halfDate) -> {
                stage = AlertStage.HALF
                label = "🟡 效期已过半（剩 $remaining 天）"
            }
            else -> {
                stage = AlertStage.SAFE
                label = "🟢 效期充裕（剩 $remaining 天）"
            }
        }

        // Determine whether a background notification should fire right now.
        // Priority: prev-day/today takes precedence over halfway (deduplicates 1-2 day foods).
        val trigger = if (!remindEnabled) {
            TriggerKind.NONE
        } else if (remaining in 0..1 && !prevDayReminded) {
            TriggerKind.PREV_DAY
        } else if (remaining > 1 && !today.isBefore(halfDate) && !halfReminded) {
            TriggerKind.HALF
        } else {
            TriggerKind.NONE
        }

        return EvalResult(
            effectiveExpiresAt = effectiveExpire.format(ISO_DATE),
            halfRemindDate = halfDate.format(ISO_DATE),
            prevDayRemindDate = prevDayDate.format(ISO_DATE),
            totalDays = totalDays,
            remainingDays = remaining,
            stage = stage,
            label = label,
            dueTrigger = trigger,
        )
    }
}
