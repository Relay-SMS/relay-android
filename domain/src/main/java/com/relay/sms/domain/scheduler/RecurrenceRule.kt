/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.scheduler

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

/**
 * Relay Pro — how a scheduled message repeats after it sends.
 *
 * The storage form is the [wireValue] string (`"daily"`, `"weekly"`,
 * `"monthly:31"`, extended with `;key=value` parts for the richer
 * rules a linked desktop can author: `i` interval, `days` weekly
 * weekdays (0 = Sunday), `until` last occurrence epoch ms, `count`
 * occurrences remaining including the pending one, `anchor` the
 * first send epoch ms, `series` the originating client key); a null
 * column is the one-time schedule every free user already has. The
 * sync wire form is the object in the desktop contract
 * (`{freq, interval, weekdays, until_ms, count}`) — converted at the
 * sync boundary, never stored. Monthly carries the anchor
 * day-of-month so a series starting on the 31st clamps to Feb 28
 * and returns to Mar 31 instead of drifting to the 28th forever.
 * Unknown strings parse to null (one-time), never a crash: an older
 * peer, a hand-edited row, or a future cadence this build does not
 * know must not break the schedule it rides on.
 */
enum class RecurrenceCadence {
    DAILY,
    WEEKLY,
    MONTHLY,
}

/**
 * One recurrence. [count] is the occurrences remaining including
 * the pending row carrying this rule (the desktop's total at
 * creation, decremented as occurrences fire or are skipped while
 * the device was off). [anchorMs] is the first send — the parity
 * anchor for interval weeks/months and the weekly weekday set.
 * [seriesKey] is the client key of a linked-device-originated
 * series, kept on spawned rows so cancelling by that key cancels
 * the whole series after the first occurrence fired.
 */
data class RecurrenceRule(
    val cadence: RecurrenceCadence,
    val anchorDay: Int? = null,
    val interval: Int = 1,
    val weekdays: Set<Int>? = null,
    val untilMs: Long? = null,
    val count: Int? = null,
    val anchorMs: Long? = null,
    val seriesKey: String? = null,
) {
    /** Whether every field is inside the desktop contract's ranges. */
    fun isValid(): Boolean =
        interval in 1..MAX_INTERVAL &&
            (anchorDay == null || anchorDay in 1..31) &&
            (weekdays == null || (weekdays.isNotEmpty() && weekdays.all { it in 0..6 })) &&
            (untilMs == null || untilMs > 0) &&
            (count == null || count in 1..MAX_COUNT) &&
            (anchorMs == null || anchorMs > 0) &&
            (seriesKey == null || SERIES_KEY.matches(seriesKey))

    /** The storage string for this rule (see the class doc). */
    val wireValue: String
        get() {
            val base = when (cadence) {
                RecurrenceCadence.DAILY -> "daily"
                RecurrenceCadence.WEEKLY -> "weekly"
                RecurrenceCadence.MONTHLY -> "monthly:${anchorDay ?: 1}"
            }
            val parts = buildList {
                if (interval != 1) add("i=$interval")
                weekdays?.takeIf { it.isNotEmpty() }?.let {
                    add("days=${it.sorted().joinToString(",")}")
                }
                untilMs?.let { add("until=$it") }
                count?.let { add("count=$it") }
                anchorMs?.let { add("anchor=$it") }
                seriesKey?.let { add("series=$it") }
            }
            return if (parts.isEmpty()) base else base + ";" + parts.joinToString(";")
        }

    /**
     * The occurrence after the one at [scheduledAtMs] (which just
     * fired), as (fire time, the rule the spawned row carries —
     * [count] decremented for the fired occurrence and for every
     * occurrence skipped while the device was off, so a daily
     * series never burst-sends missed days on boot). Null when the
     * series has ended: [count] exhausted or the next occurrence
     * past [untilMs]. Times are local wall-clock in [zone] — a
     * daily 9:00 rule stays 9:00 across DST, monthly keeps the
     * anchor day clamped, weekly weeks are Sunday-based from the
     * anchor's week and every [interval]-th week contributes its
     * [weekdays] (absent = the anchor's weekday; the anchor itself
     * is always the first occurrence).
     */
    fun nextOccurrence(
        scheduledAtMs: Long,
        nowMs: Long,
        zone: ZoneId,
    ): Pair<Long, RecurrenceRule>? {
        var remaining = count?.minus(1)
        var result: Pair<Long, RecurrenceRule>? = null
        if (remaining == null || remaining > 0) {
            val anchor = anchorMs ?: scheduledAtMs
            var searching = true
            for (candidate in occurrencesAfter(anchor, scheduledAtMs, zone)) {
                if (!searching) break
                when {
                    untilMs != null && candidate > untilMs -> searching = false
                    candidate > nowMs -> {
                        result = candidate to copy(count = remaining)
                        searching = false
                    }
                    // Missed while off: skipped, and it consumes the count.
                    remaining != null -> {
                        remaining -= 1
                        if (remaining <= 0) searching = false
                    }
                }
            }
        }
        return result
    }

    /**
     * The next fire time after [scheduledAtMs], or [scheduledAtMs]
     * itself when the series has ended (see [nextOccurrence] —
     * callers that spawn rows use that, so an ended series spawns
     * nothing).
     */
    fun nextAfter(scheduledAtMs: Long, nowMs: Long, zone: ZoneId): Long =
        nextOccurrence(scheduledAtMs, nowMs, zone)?.first ?: scheduledAtMs

    /** Occurrence times strictly after [afterMs], in order, bounded. */
    private fun occurrencesAfter(anchorMs: Long, afterMs: Long, zone: ZoneId): Sequence<Long> =
        sequence {
            val anchor = Instant.ofEpochMilli(anchorMs).atZone(zone)
            var produced = 0
            when (cadence) {
                RecurrenceCadence.DAILY -> {
                    var day = anchor
                    while (produced < MAX_STEPS) {
                        val t = day.toInstant().toEpochMilli()
                        if (t > afterMs) {
                            yield(t)
                            produced++
                        }
                        day = day.plusDays(interval.toLong())
                    }
                }
                RecurrenceCadence.MONTHLY -> {
                    var month = anchor.withDayOfMonth(1)
                    while (produced < MAX_STEPS) {
                        val day = minOf(
                            anchorDay ?: anchor.dayOfMonth,
                            month.toLocalDate().lengthOfMonth(),
                        )
                        val t = month.withDayOfMonth(day).toInstant().toEpochMilli()
                        if (t > afterMs) {
                            yield(t)
                            produced++
                        }
                        month = month.plusMonths(interval.toLong())
                    }
                }
                RecurrenceCadence.WEEKLY -> {
                    val days = weekdays?.sorted()
                        ?: listOf(anchor.dayOfWeek.toSundayZero())
                    // Sunday of the anchor's week, at the anchor's time.
                    val weekStart = anchor.minusDays(anchor.dayOfWeek.toSundayZero().toLong())
                    var weekOffset = 0L
                    while (produced < MAX_STEPS) {
                        for (weekday in days) {
                            val t = weekStart.plusWeeks(weekOffset)
                                .plusDays(weekday.toLong())
                                .toInstant().toEpochMilli()
                            // The anchor is the first occurrence; a
                            // selected weekday earlier in its week is not.
                            if (t >= anchorMs && t > afterMs) {
                                yield(t)
                                produced++
                            }
                        }
                        weekOffset += interval
                    }
                }
            }
        }

    companion object {
        /** The largest interval the desktop contract allows. */
        const val MAX_INTERVAL: Int = 52

        /** The largest total occurrence count the desktop contract allows. */
        const val MAX_COUNT: Int = 1000

        private const val MAX_STEPS: Int = 10_000
        private val SERIES_KEY = Regex("[A-Za-z0-9._:-]{1,128}")

        /**
         * The rule for a storage string, or null for one-time
         * (null, blank, or anything this build does not recognise).
         * A bare `"monthly"` anchors on [fallbackAnchorDay] (the
         * scheduled day), so a peer that omits the anchor still
         * repeats monthly.
         */
        fun parse(wire: String?, fallbackAnchorDay: Int = 1): RecurrenceRule? {
            val value = wire?.trim().orEmpty()
            if (value.isEmpty()) return null
            val segments = value.split(";")
            val base = segments.first().trim().lowercase()
            val cadenceRule = when {
                base == "daily" -> RecurrenceRule(RecurrenceCadence.DAILY)
                base == "weekly" -> RecurrenceRule(RecurrenceCadence.WEEKLY)
                base == "monthly" -> RecurrenceRule(
                    RecurrenceCadence.MONTHLY,
                    fallbackAnchorDay.coerceIn(1, 31),
                )
                base.startsWith("monthly:") -> base.removePrefix("monthly:")
                    .toIntOrNull()
                    ?.takeIf { it in 1..31 }
                    ?.let { RecurrenceRule(RecurrenceCadence.MONTHLY, it) }
                else -> null
            } ?: return null
            var rule = cadenceRule
            for (segment in segments.drop(1)) {
                val key = segment.substringBefore("=").trim().lowercase()
                val raw = segment.substringAfter("=", "").trim()
                rule = when (key) {
                    "i" -> raw.toIntOrNull()?.let { rule.copy(interval = it) }
                    "days" -> raw.split(",").map { it.trim().toIntOrNull() }
                        .takeIf { days -> days.all { it != null } }
                        ?.let { rule.copy(weekdays = it.filterNotNull().toSet()) }
                    "until" -> raw.toLongOrNull()?.let { rule.copy(untilMs = it) }
                    "count" -> raw.toIntOrNull()?.let { rule.copy(count = it) }
                    "anchor" -> raw.toLongOrNull()?.let { rule.copy(anchorMs = it) }
                    "series" -> rule.copy(seriesKey = raw)
                    else -> null
                } ?: return null
            }
            return rule.takeIf { it.isValid() }
        }

        /** The rule a picker selection means for a first send at [firstSendAtMs]. */
        fun forCadence(
            cadence: RecurrenceCadence?,
            firstSendAtMs: Long,
            zone: ZoneId,
        ): RecurrenceRule? = forCustom(
            cadence = cadence,
            interval = 1,
            weekdays = null,
            untilMs = null,
            count = null,
            firstSendAtMs = firstSendAtMs,
            zone = zone,
        )

        /**
         * The rule a custom picker selection means for a first send
         * at [firstSendAtMs]: every [interval] days / weeks / months,
         * weekly on [weekdays] (0 = Sunday; ignored for the other
         * cadences, where the sync contract forbids it), ending at
         * [untilMs] (inclusive) or after [count] occurrences total
         * including the first — the desktop contract's fields, so a
         * phone-authored custom series syncs to linked devices
         * unchanged. Null when [cadence] is null (one-time) or any
         * field is outside the contract's ranges ([isValid]): the
         * picker gates its confirm button on the same ranges, so a
         * null here means a programming error, never user input to
         * silently reinterpret.
         */
        fun forCustom(
            cadence: RecurrenceCadence?,
            interval: Int,
            weekdays: Set<Int>?,
            untilMs: Long?,
            count: Int?,
            firstSendAtMs: Long,
            zone: ZoneId,
        ): RecurrenceRule? = cadence?.let {
            RecurrenceRule(
                cadence = it,
                anchorDay = if (it == RecurrenceCadence.MONTHLY) {
                    Instant.ofEpochMilli(firstSendAtMs).atZone(zone).dayOfMonth
                } else {
                    null
                },
                interval = interval,
                weekdays = weekdays?.takeIf { days ->
                    it == RecurrenceCadence.WEEKLY && days.isNotEmpty()
                },
                untilMs = untilMs,
                count = count,
                anchorMs = firstSendAtMs,
            ).takeIf { rule -> rule.isValid() }
        }
    }
}

/** Sunday = 0 … Saturday = 6, the desktop contract's numbering. */
private fun DayOfWeek.toSundayZero(): Int = value % 7
