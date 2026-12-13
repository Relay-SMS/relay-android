/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.scheduler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Relay Pro — the recurrence rule: wire parsing (unknown =
 * one-time, never a crash), daily / weekly steps keeping the
 * local time across DST, the monthly anchor day clamping and
 * returning (Jan 31 → Feb 28 → Mar 31), and missed occurrences
 * advancing to the future instead of burst-sending.
 */
class RecurrenceRuleTest {

    private val utc: ZoneId = ZoneId.of("UTC")
    private val newYork: ZoneId = ZoneId.of("America/New_York")

    private fun epoch(
        zone: ZoneId,
        year: Int,
        month: Int,
        day: Int,
        hour: Int = 9,
        minute: Int = 0,
    ): Long = LocalDateTime.of(year, month, day, hour, minute)
        .atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `wire values parse and round-trip`() {
        assertThat(RecurrenceRule.parse("daily")?.wireValue).isEqualTo("daily")
        assertThat(RecurrenceRule.parse("weekly")?.wireValue).isEqualTo("weekly")
        assertThat(RecurrenceRule.parse("monthly:31")?.wireValue).isEqualTo("monthly:31")
        assertThat(RecurrenceRule.parse(" monthly:1 ")?.wireValue).isEqualTo("monthly:1")
        // A bare monthly anchors on the fallback (the scheduled day).
        assertThat(RecurrenceRule.parse("monthly", fallbackAnchorDay = 15)?.wireValue)
            .isEqualTo("monthly:15")
    }

    @Test
    fun `unknown or malformed values are one-time, never a crash`() {
        assertThat(RecurrenceRule.parse(null)).isNull()
        assertThat(RecurrenceRule.parse("")).isNull()
        assertThat(RecurrenceRule.parse("hourly")).isNull()
        assertThat(RecurrenceRule.parse("monthly:0")).isNull()
        assertThat(RecurrenceRule.parse("monthly:32")).isNull()
        assertThat(RecurrenceRule.parse("monthly:abc")).isNull()
    }

    @Test
    fun `daily and weekly step one period, keeping local time`() {
        val start = epoch(utc, 2026, 12, 11)
        assertThat(
            RecurrenceRule(RecurrenceCadence.DAILY).nextAfter(start, start, utc),
        ).isEqualTo(epoch(utc, 2026, 12, 12))
        assertThat(
            RecurrenceRule(RecurrenceCadence.WEEKLY).nextAfter(start, start, utc),
        ).isEqualTo(epoch(utc, 2026, 12, 18))
    }

    @Test
    fun `daily keeps 9am local across the spring DST jump`() {
        // 2026-03-08 is the US spring-forward; 9am stays 9am.
        val start = epoch(newYork, 2026, 3, 7)
        val next = RecurrenceRule(RecurrenceCadence.DAILY).nextAfter(start, start, newYork)
        assertThat(next).isEqualTo(epoch(newYork, 2026, 3, 8))
    }

    @Test
    fun `monthly anchor clamps to February and returns to the 31st`() {
        val rule = RecurrenceRule(RecurrenceCadence.MONTHLY, anchorDay = 31)
        val jan31 = epoch(utc, 2027, 1, 31)
        val feb = rule.nextAfter(jan31, jan31, utc)
        assertThat(feb).isEqualTo(epoch(utc, 2027, 2, 28))
        val mar = rule.nextAfter(feb, feb, utc)
        assertThat(mar).isEqualTo(epoch(utc, 2027, 3, 31))
    }

    @Test
    fun `monthly anchor hits Feb 29 in a leap year`() {
        val rule = RecurrenceRule(RecurrenceCadence.MONTHLY, anchorDay = 31)
        val jan31 = epoch(utc, 2028, 1, 31)
        assertThat(rule.nextAfter(jan31, jan31, utc)).isEqualTo(epoch(utc, 2028, 2, 29))
    }

    @Test
    fun `missed occurrences advance to the future, no burst`() {
        val rule = RecurrenceRule(RecurrenceCadence.DAILY)
        val start = epoch(utc, 2026, 12, 1)
        val now = epoch(utc, 2026, 12, 11, hour = 10)
        // Dec 2..11 9am are all past; the next is Dec 12 9am.
        assertThat(rule.nextAfter(start, now, utc)).isEqualTo(epoch(utc, 2026, 12, 12))
    }

    @Test
    fun `forCadence anchors monthly on the first send day`() {
        val first = epoch(utc, 2027, 1, 31, hour = 18, minute = 30)
        assertThat(
            RecurrenceRule.forCadence(RecurrenceCadence.MONTHLY, first, utc)?.wireValue,
        ).isEqualTo("monthly:31;anchor=$first")
        assertThat(RecurrenceRule.forCadence(null, first, utc)).isNull()
        assertThat(
            RecurrenceRule.forCadence(RecurrenceCadence.DAILY, first, utc)?.wireValue,
        ).isEqualTo("daily;anchor=$first")
    }

    @Test
    fun `extended storage round-trips and rejects out-of-range parts`() {
        val wire = "weekly;i=2;days=1,3;until=9999999999999;count=5;anchor=123456789;series=abc-123"
        val rule = RecurrenceRule.parse(wire)
        assertThat(rule?.wireValue).isEqualTo(wire)
        assertThat(rule?.weekdays).containsExactly(1, 3)
        assertThat(rule?.seriesKey).isEqualTo("abc-123")
        assertThat(RecurrenceRule.parse("daily;i=0")).isNull()
        assertThat(RecurrenceRule.parse("daily;i=53")).isNull()
        assertThat(RecurrenceRule.parse("weekly;days=7")).isNull()
        assertThat(RecurrenceRule.parse("daily;count=1001")).isNull()
        assertThat(RecurrenceRule.parse("daily;bogus=1")).isNull()
    }

    @Test
    fun `interval and count advance and end the series`() {
        // 2026-12-11 is a Friday. Every 3 days, 3 total.
        val start = epoch(utc, 2026, 12, 11)
        val rule = RecurrenceRule(
            RecurrenceCadence.DAILY,
            interval = 3,
            count = 3,
            anchorMs = start,
        )
        val second = rule.nextOccurrence(start, start, utc)
        assertThat(second?.first).isEqualTo(epoch(utc, 2026, 12, 14))
        assertThat(second?.second?.count).isEqualTo(2)
        val third = second!!.second.nextOccurrence(second.first, second.first, utc)
        assertThat(third?.first).isEqualTo(epoch(utc, 2026, 12, 17))
        assertThat(third?.second?.count).isEqualTo(1)
        assertThat(third!!.second.nextOccurrence(third.first, third.first, utc)).isNull()
    }

    @Test
    fun `weekly weekdays skip earlier days in the anchor week`() {
        // Anchor Friday 2026-12-11 09:00 UTC; Mon+Fri every 2 weeks.
        val start = epoch(utc, 2026, 12, 11)
        val rule = RecurrenceRule(
            RecurrenceCadence.WEEKLY,
            interval = 2,
            weekdays = setOf(1, 5),
            anchorMs = start,
        )
        // Mon 2026-12-07 is before the anchor (not an occurrence);
        // the next is Mon of the week after next: 2026-12-21.
        val next = rule.nextOccurrence(start, start, utc)
        assertThat(next?.first).isEqualTo(epoch(utc, 2026, 12, 21))
        val after = rule.nextOccurrence(next!!.first, next.first, utc)
        assertThat(after?.first).isEqualTo(epoch(utc, 2026, 12, 25))
    }

    @Test
    fun `until is inclusive and missed occurrences consume count`() {
        val start = epoch(utc, 2026, 12, 11)
        val until = epoch(utc, 2026, 12, 13)
        val rule = RecurrenceRule(
            RecurrenceCadence.DAILY,
            untilMs = until,
            anchorMs = start,
        )
        assertThat(rule.nextOccurrence(start, start, utc)?.first)
            .isEqualTo(epoch(utc, 2026, 12, 12))
        assertThat(
            rule.nextOccurrence(epoch(utc, 2026, 12, 12), epoch(utc, 2026, 12, 12), utc)?.first,
        ).isEqualTo(until)
        assertThat(rule.nextOccurrence(until, until, utc)).isNull()
        // Off for two days with count 3: both missed consume it.
        val counted = RecurrenceRule(
            RecurrenceCadence.DAILY,
            count = 3,
            anchorMs = start,
        )
        assertThat(
            counted.nextOccurrence(start, epoch(utc, 2026, 12, 14), utc),
        ).isNull()
    }

    @Test
    fun `forCustom builds the picker rule and refuses out-of-range fields`() {
        // Wed Dec 9, 2026 9am UTC; every 2 weeks Mon+Fri, 5 total.
        val first = epoch(utc, 2026, 12, 9)
        val rule = RecurrenceRule.forCustom(
            cadence = RecurrenceCadence.WEEKLY,
            interval = 2,
            weekdays = setOf(5, 1),
            untilMs = null,
            count = 5,
            firstSendAtMs = first,
            zone = utc,
        )
        assertThat(rule?.wireValue).isEqualTo("weekly;i=2;days=1,5;count=5;anchor=$first")
        // Weekdays are weekly-only on the wire: dropped elsewhere.
        assertThat(
            RecurrenceRule.forCustom(RecurrenceCadence.DAILY, 3, setOf(1), null, null, first, utc,)?.wireValue,
        ).isEqualTo("daily;i=3;anchor=$first")
        // Monthly custom anchors on the first send's day, until kept.
        val until = epoch(utc, 2027, 6, 30)
        assertThat(
            RecurrenceRule.forCustom(
                cadence = RecurrenceCadence.MONTHLY,
                interval = 2,
                weekdays = null,
                untilMs = until,
                count = null,
                firstSendAtMs = epoch(utc, 2027, 1, 31),
                zone = utc,
            )?.wireValue,
        ).isEqualTo("monthly:31;i=2;until=$until;anchor=${epoch(utc, 2027, 1, 31)}")
        // Out-of-range fields refuse instead of clamping.
        assertThat(
            RecurrenceRule.forCustom(RecurrenceCadence.DAILY, 0, null, null, null, first, utc,),
        ).isNull()
        assertThat(
            RecurrenceRule.forCustom(RecurrenceCadence.DAILY, 53, null, null, null, first, utc,),
        ).isNull()
        assertThat(
            RecurrenceRule.forCustom(RecurrenceCadence.WEEKLY, 1, setOf(7), null, null, first, utc,),
        ).isNull()
        assertThat(
            RecurrenceRule.forCustom(RecurrenceCadence.DAILY, 1, null, null, 1001, first, utc,),
        ).isNull()
        assertThat(
            RecurrenceRule.forCustom(null, 1, null, null, null, first, utc),
        ).isNull()
    }

    @Test
    fun `selection validity gates the picker and plain rows ignore custom fields`() {
        val first = epoch(utc, 2026, 12, 9)
        assertThat(RecurrenceSelection().isValid).isTrue()
        assertThat(RecurrenceSelection().toRule(first, utc)).isNull()
        // Plain weekly with stale custom fields left over from an
        // earlier Custom visit still means plain weekly.
        val plain = RecurrenceSelection(
            cadence = RecurrenceCadence.WEEKLY,
            custom = false,
            interval = 2,
            weekdays = setOf(1, 5),
            count = 5,
        )
        assertThat(plain.isValid).isTrue()
        assertThat(plain.toRule(first, utc)?.wireValue).isEqualTo("weekly;anchor=$first")
        // Custom needs an in-range interval, a weekday when weekly,
        // and an in-range count when it ends by count.
        val custom = plain.copy(custom = true)
        assertThat(custom.isValid).isTrue()
        assertThat(custom.toRule(first, utc)?.wireValue)
            .isEqualTo("weekly;i=2;days=1,5;count=5;anchor=$first")
        assertThat(custom.copy(interval = 0).isValid).isFalse()
        assertThat(custom.copy(interval = 53).isValid).isFalse()
        assertThat(custom.copy(weekdays = emptySet()).isValid).isFalse()
        assertThat(custom.copy(weekdays = null).isValid).isFalse()
        assertThat(custom.copy(count = 0).isValid).isFalse()
        assertThat(custom.copy(count = 1001).isValid).isFalse()
        val dailyCustom = custom.copy(
            cadence = RecurrenceCadence.DAILY,
            weekdays = null,
        )
        assertThat(dailyCustom.isValid).isTrue()
    }
}
