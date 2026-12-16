/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.carrier

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate

/**
 * The encrypted-SMS segment counter: category totals, per-address
 * attribution, persistence across instances (process restart),
 * calendar-month rollover, and manual reset.
 */
class EncryptedSmsCounterTest {

    @TempDir
    lateinit var dir: File

    private fun counter(today: () -> LocalDate) =
        EncryptedSmsCounter(File(dir, "counter.tsv"), today)

    @Test
    fun `segments count by category and address, MMS stays separate`() {
        val counter = counter { LocalDate.of(2026, 12, 15) }
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15557654321")
        counter.recordMms()
        counter.recordMms()

        val snapshot = counter.snapshot()
        assertThat(snapshot.month).isEqualTo("2026-12")
        assertThat(snapshot.userMessageSegments).isEqualTo(2L)
        assertThat(snapshot.internalSegments).isEqualTo(1L)
        assertThat(snapshot.mediaKeySegments).isEqualTo(1L)
        assertThat(snapshot.totalSegments).isEqualTo(4L)
        assertThat(snapshot.mmsDispatched).isEqualTo(2L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(3L)
        assertThat(counter.segmentsFor(listOf("+15551234567", "+15557654321"))).isEqualTo(4L)
        assertThat(counter.segmentsFor(listOf("+19999999999"))).isEqualTo(0L)
    }

    @Test
    fun `counts persist across instances`() {
        val first = counter { LocalDate.of(2026, 12, 15) }
        first.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        first.recordMms()

        val second = counter { LocalDate.of(2026, 12, 20) }
        assertThat(second.snapshot().totalSegments).isEqualTo(1L)
        assertThat(second.snapshot().mmsDispatched).isEqualTo(1L)
        assertThat(second.segmentsFor(listOf("+15551234567"))).isEqualTo(1L)
    }

    @Test
    fun `a new calendar month starts from zero`() {
        var today = LocalDate.of(2026, 12, 31)
        val counter = counter { today }
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        assertThat(counter.snapshot().totalSegments).isEqualTo(1L)

        today = LocalDate.of(2027, 1, 1)
        assertThat(counter.snapshot().month).isEqualTo("2027-01")
        assertThat(counter.snapshot().totalSegments).isEqualTo(0L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(0L)
    }

    @Test
    fun `manual reset re-anchors the cycle to today`() {
        var today = LocalDate.of(2026, 12, 15)
        val counter = counter { today }
        counter.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        counter.reset()
        assertThat(counter.snapshot().cycleStart).isEqualTo(LocalDate.of(2026, 12, 15))
        assertThat(counter.snapshot().resetDay).isEqualTo(15)
        assertThat(counter.snapshot().nextReset).isEqualTo(LocalDate.of(2027, 1, 15))

        today = LocalDate.of(2027, 1, 14)
        counter.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        assertThat(counter.snapshot().totalSegments).isEqualTo(1L)
        today = LocalDate.of(2027, 1, 15)
        assertThat(counter.snapshot().totalSegments).isEqualTo(0L)
        assertThat(counter.snapshot().cycleStart).isEqualTo(LocalDate.of(2027, 1, 15))
    }

    @Test
    fun `picking a passed reset day keeps counts until next month`() {
        var today = LocalDate.of(2026, 12, 20)
        val counter = counter { today }
        counter.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        counter.setResetDay(15)
        assertThat(counter.snapshot().totalSegments).isEqualTo(1L)
        assertThat(counter.snapshot().nextReset).isEqualTo(LocalDate.of(2027, 1, 15))
        today = LocalDate.of(2027, 1, 15)
        assertThat(counter.snapshot().totalSegments).isEqualTo(0L)
    }

    @Test
    fun `reset day clamps in short months`() {
        var today = LocalDate.of(2027, 1, 31)
        val counter = counter { today }
        counter.reset()
        assertThat(counter.snapshot().nextReset).isEqualTo(LocalDate.of(2027, 2, 28))
        today = LocalDate.of(2027, 2, 28)
        assertThat(counter.snapshot().cycleStart).isEqualTo(LocalDate.of(2027, 2, 28))
        assertThat(counter.snapshot().nextReset).isEqualTo(LocalDate.of(2027, 3, 31))
    }

    @Test
    fun `manual reset zeroes everything`() {
        val counter = counter { LocalDate.of(2026, 12, 15) }
        counter.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15551234567")
        counter.recordMms()
        counter.reset()

        assertThat(counter.snapshot().totalSegments).isEqualTo(0L)
        assertThat(counter.snapshot().mmsDispatched).isEqualTo(0L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(0L)
    }
}
