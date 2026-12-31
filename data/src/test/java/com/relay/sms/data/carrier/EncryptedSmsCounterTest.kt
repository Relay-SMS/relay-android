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
 * The SMS segment counter: plain + encrypted category totals, per-address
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
        counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15557654321")
        counter.recordMms()
        counter.recordMms()

        val snapshot = counter.snapshot()
        assertThat(snapshot.month).isEqualTo("2026-12")
        assertThat(snapshot.plainSegments).isEqualTo(2L)
        assertThat(snapshot.userMessageSegments).isEqualTo(2L)
        assertThat(snapshot.internalSegments).isEqualTo(1L)
        assertThat(snapshot.mediaKeySegments).isEqualTo(1L)
        assertThat(snapshot.encryptedSegments).isEqualTo(4L)
        assertThat(snapshot.totalSegments).isEqualTo(6L)
        assertThat(snapshot.mmsDispatched).isEqualTo(2L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(5L)
        assertThat(counter.segmentsFor(listOf("+15551234567", "+15557654321"))).isEqualTo(6L)
        assertThat(counter.segmentsFor(listOf("+19999999999"))).isEqualTo(0L)
        // The snapshot carries the per-address map (canonical
        // keys) the hub sends to linked devices; MMS is not
        // in it. Canonical duplicates count once.
        assertThat(snapshot.perAddressSegments)
            .containsExactlyEntriesIn(
                mapOf("5551234567" to 5L, "5557654321" to 1L),
            )
        assertThat(
            counter.segmentsFor(listOf("+15551234567", "5551234567")),
        ).isEqualTo(5L)
    }

    @Test
    fun `automatic segments never attribute to a different number`() {
        // Kristin, 2026-12-29: a non-Relay thread's pill read
        // 4 for a 2-segment text. Attribution is per canonical
        // address, never per conversation and never by suffix:
        // automatic segments sent to another number (or to a
        // same-suffix number in a different area code) must
        // not land on this thread, while a segment sent to
        // this number from any conversation (a group signal
        // to this member, a discovery probe) does count here.
        val counter = counter { LocalDate.of(2026, 12, 29) }
        counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+16475550101")
        counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "6475550101")
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+12155550101",
            InternalSignalBucket.DIRECT_SETUP,
        )
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15557654321",
            InternalSignalBucket.PROBES,
        )
        assertThat(counter.segmentsFor(listOf("+16475550101"))).isEqualTo(2L)
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "6475550101",
            InternalSignalBucket.PROBES,
        )
        assertThat(counter.segmentsFor(listOf("+16475550101"))).isEqualTo(3L)
    }

    @Test
    fun `counts persist across instances`() {
        val first = counter { LocalDate.of(2026, 12, 15) }
        first.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+15551234567")
        first.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        first.recordMms()

        val second = counter { LocalDate.of(2026, 12, 20) }
        assertThat(second.snapshot().plainSegments).isEqualTo(1L)
        assertThat(second.snapshot().totalSegments).isEqualTo(2L)
        assertThat(second.snapshot().mmsDispatched).isEqualTo(1L)
        assertThat(second.segmentsFor(listOf("+15551234567"))).isEqualTo(2L)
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
        counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15551234567")
        counter.recordMms()
        counter.reset()

        assertThat(counter.snapshot().totalSegments).isEqualTo(0L)
        assertThat(counter.snapshot().mmsDispatched).isEqualTo(0L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(0L)
    }

    @Test
    fun `average is message segments per message, nothing else`() {
        val counter = counter { LocalDate.of(2026, 12, 15) }
        repeat(10) {
            counter.recordSegment(EncryptedSmsCategory.PLAIN_SMS, "+15551234567")
        }
        // One emoji in 2 fragments, amid a day of automatic
        // traffic and a media key: the average reads 2.0, not
        // the automatic-inflated figure (2026-12-16: one
        // message, 258 automatic, average showed 260.0).
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        counter.recordSegment(EncryptedSmsCategory.USER_MESSAGE, "+15551234567")
        repeat(258) {
            counter.recordSegment(
                EncryptedSmsCategory.INTERNAL,
                "+15551234567",
                InternalSignalBucket.PRESENCE,
            )
        }
        counter.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15551234567")
        counter.recordEncryptedMessage()
        val snapshot = counter.snapshot()
        assertThat(snapshot.totalSegments).isEqualTo(271L)
        assertThat(snapshot.averageSegmentsPerMessage).isEqualTo(2.0)
    }

    @Test
    fun `automatic segments break down by signal kind and persist`() {
        val first = counter { LocalDate.of(2026, 12, 15) }
        repeat(3) {
            first.recordSegment(
                EncryptedSmsCategory.INTERNAL,
                "+15551234567",
                InternalSignalBucket.PRESENCE,
            )
        }
        first.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.TYPING,
        )
        first.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.READ_RECEIPTS,
        )
        // No kind recorded: still attributed, to OTHER, so the
        // rows sum to the automatic total.
        first.recordSegment(EncryptedSmsCategory.INTERNAL, "+15551234567")
        // A media key is its own category, never in the breakdown.
        first.recordSegment(EncryptedSmsCategory.MEDIA_KEY, "+15551234567")

        val snapshot = counter { LocalDate.of(2026, 12, 16) }.snapshot()
        assertThat(snapshot.internalSegments).isEqualTo(6L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.PRESENCE)).isEqualTo(3L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.TYPING)).isEqualTo(1L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.READ_RECEIPTS)).isEqualTo(1L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.PROFILE_AVATAR)).isEqualTo(0L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.OTHER)).isEqualTo(1L)
        assertThat(snapshot.internalBreakdown.values.sum())
            .isEqualTo(snapshot.internalSegments)
    }

    @Test
    fun `pre-breakdown automatic counts load as other`() {
        // A counter file from before the breakdown existed:
        // 258 automatic segments with no kind recorded.
        File(dir, "counter.tsv").writeText(
            "month\t2026-12\n" +
                "resetDay\t5\n" +
                "cycleStart\t2026-12-05\n" +
                "plain\t0\n" +
                "user\t2\n" +
                "internal\t258\n" +
                "mediaKey\t0\n" +
                "mms\t3\n" +
                "messages\t1\n",
        )
        val counter = counter { LocalDate.of(2026, 12, 16) }
        val snapshot = counter.snapshot()
        assertThat(snapshot.internalSegments).isEqualTo(258L)
        assertThat(snapshot.internalSegments(InternalSignalBucket.OTHER)).isEqualTo(258L)
        assertThat(snapshot.internalBreakdown.values.sum()).isEqualTo(258L)
        // New traffic attributes to its own kind on top.
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.PRESENCE,
        )
        val after = counter.snapshot()
        assertThat(after.internalSegments).isEqualTo(259L)
        assertThat(after.internalSegments(InternalSignalBucket.PRESENCE)).isEqualTo(1L)
        assertThat(after.internalSegments(InternalSignalBucket.OTHER)).isEqualTo(258L)
    }

    @Test
    fun `reset and rollover clear the breakdown`() {
        var today = LocalDate.of(2026, 12, 15)
        val counter = counter { today }
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.PRESENCE,
        )
        counter.reset()
        assertThat(counter.snapshot().internalBreakdown.values.sum()).isEqualTo(0L)
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.TYPING,
        )
        today = LocalDate.of(2027, 1, 15)
        val rolled = counter.snapshot()
        assertThat(rolled.internalSegments).isEqualTo(0L)
        assertThat(rolled.internalBreakdown.values.sum()).isEqualTo(0L)
    }

    @Test
    fun `repair stats persist and clear with the cycle`() {
        var today = LocalDate.of(2026, 12, 15)
        val counter = counter { today }
        counter.recordRepairRun(attempted = 3, recovered = 2, failed = 1, smsSegments = 0)
        counter.recordRepairRun(attempted = 1, recovered = 0, failed = 1, smsSegments = 0)
        val snapshot = counter.snapshot()
        assertThat(snapshot.repairRuns).isEqualTo(2L)
        assertThat(snapshot.repairAttempted).isEqualTo(4L)
        assertThat(snapshot.repairRecovered).isEqualTo(2L)
        assertThat(snapshot.repairFailed).isEqualTo(2L)
        assertThat(snapshot.repairSmsSegments).isEqualTo(0L)
        // Persisted: a fresh counter over the same file reads them.
        val reloaded = counter { today }.snapshot()
        assertThat(reloaded.repairRuns).isEqualTo(2L)
        assertThat(reloaded.repairAttempted).isEqualTo(4L)
        // Manual reset zeroes them with every other count.
        counter.reset()
        assertThat(counter.snapshot().repairRuns).isEqualTo(0L)
        assertThat(counter.snapshot().repairAttempted).isEqualTo(0L)
        // And the automatic cycle rollover clears them too.
        counter.recordRepairRun(attempted = 1, recovered = 1, failed = 0, smsSegments = 0)
        today = LocalDate.of(2027, 1, 15)
        val rolled = counter.snapshot()
        assertThat(rolled.repairRuns).isEqualTo(0L)
        assertThat(rolled.repairRecovered).isEqualTo(0L)
    }

    @Test
    fun `repair sms canary only counts sends during a repair feed`() {
        val counter = counter { LocalDate.of(2026, 12, 17) }
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.PRESENCE,
        )
        assertThat(counter.snapshot().repairSmsSegments).isEqualTo(0L)
        counter.beginRepairFeed()
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.PROBES,
        )
        counter.endRepairFeed()
        assertThat(counter.snapshot().repairSmsSegments).isEqualTo(1L)
    }

    @Test
    fun `legacy handshake bucket migrates into sub-breakdown aggregate`() {
        File(dir, "counter.tsv").writeText(
            "month\t2026-12\n" +
                "resetDay\t1\n" +
                "cycleStart\t2026-12-01\n" +
                "internal\t161\n" +
                "internalKind\tHANDSHAKE_KEYS\t161\n",
        )
        val counter = counter { LocalDate.of(2026, 12, 17) }
        assertThat(counter.snapshot().handshakeKeySegments).isEqualTo(161L)
        assertThat(
            counter.snapshot().internalSegments(
                InternalSignalBucket.HANDSHAKE_LEGACY,
            ),
        ).isEqualTo(161L)
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.PROBES,
        )
        counter.recordSegment(
            EncryptedSmsCategory.INTERNAL,
            "+15551234567",
            InternalSignalBucket.BUNDLES,
        )
        val after = counter.snapshot()
        assertThat(after.handshakeKeySegments).isEqualTo(163L)
        assertThat(after.internalSegments(InternalSignalBucket.PROBES)).isEqualTo(1L)
        assertThat(after.internalSegments(InternalSignalBucket.BUNDLES)).isEqualTo(1L)
        assertThat(after.internalBreakdown.values.sum())
            .isEqualTo(after.internalSegments)
    }

    @Test
    fun `direct extras buckets persist and clear with the cycle`() {
        var today = LocalDate.of(2026, 12, 15)
        val counter = counter { today }
        // Two setup segments and one fallback typing segment:
        // all three are automatic segments in the total, with
        // setup/fallback as attribution subsets, never added.
        counter.recordDirectSetupSegment("+15551234567")
        counter.recordDirectSetupSegment("+15551234567")
        counter.recordFallbackExtraSegment(
            "+15551234567",
            InternalSignalBucket.TYPING,
        )
        repeat(5) { counter.recordDirectExtraCarried() }
        repeat(4) { counter.recordDirectTextCarried() }
        counter.recordDirectMediaCarried(100_000L)
        counter.recordDirectMediaCarried(50_000L)
        counter.recordDirectMediaFallback()
        // 90s + 45s of connection = 2 whole minutes.
        counter.recordDirectConnectedDuration(90_000L)
        counter.recordDirectConnectedDuration(45_000L)
        counter.recordDirectConnectedDuration(-1L)
        repeat(3) { counter.recordFallbackExtraSuppressed() }

        val snapshot = counter.snapshot()
        assertThat(snapshot.internalSegments).isEqualTo(3L)
        assertThat(snapshot.totalSegments).isEqualTo(3L)
        assertThat(snapshot.directSetupSmsSegments).isEqualTo(2L)
        assertThat(
            snapshot.internalSegments(InternalSignalBucket.DIRECT_SETUP),
        ).isEqualTo(2L)
        assertThat(snapshot.handshakeKeySegments).isEqualTo(0L)
        assertThat(snapshot.internalBreakdown.values.sum())
            .isEqualTo(snapshot.internalSegments)
        assertThat(snapshot.directExtrasCarried).isEqualTo(5L)
        assertThat(snapshot.directTextsCarried).isEqualTo(4L)
        assertThat(snapshot.directMediaCarried).isEqualTo(2L)
        assertThat(snapshot.directMediaBytesCarried).isEqualTo(150_000L)
        assertThat(snapshot.directMediaFallbacks).isEqualTo(1L)
        assertThat(snapshot.directConnectedMinutes).isEqualTo(2L)
        assertThat(snapshot.fallbackExtrasSmsSegments).isEqualTo(1L)
        assertThat(snapshot.fallbackExtrasSuppressed).isEqualTo(3L)
        assertThat(counter.segmentsFor(listOf("+15551234567"))).isEqualTo(3L)

        // Persisted: a fresh counter over the same file reads
        // them, connected milliseconds included.
        val reloaded = counter { today }.snapshot()
        assertThat(reloaded.directSetupSmsSegments).isEqualTo(2L)
        assertThat(reloaded.directExtrasCarried).isEqualTo(5L)
        assertThat(reloaded.directTextsCarried).isEqualTo(4L)
        assertThat(reloaded.directConnectedMinutes).isEqualTo(2L)
        assertThat(reloaded.fallbackExtrasSmsSegments).isEqualTo(1L)
        assertThat(reloaded.fallbackExtrasSuppressed).isEqualTo(3L)

        // Manual reset zeroes them with every other count.
        counter.reset()
        val reset = counter.snapshot()
        assertThat(reset.directSetupSmsSegments).isEqualTo(0L)
        assertThat(reset.directExtrasCarried).isEqualTo(0L)
        assertThat(reset.directTextsCarried).isEqualTo(0L)
        assertThat(reset.directConnectedMinutes).isEqualTo(0L)
        assertThat(reset.fallbackExtrasSmsSegments).isEqualTo(0L)
        assertThat(reset.fallbackExtrasSuppressed).isEqualTo(0L)

        // And the automatic cycle rollover clears them too.
        counter.recordDirectExtraCarried()
        counter.recordDirectTextCarried()
        counter.recordDirectConnectedDuration(120_000L)
        counter.recordFallbackExtraSuppressed()
        today = LocalDate.of(2027, 1, 15)
        val rolled = counter.snapshot()
        assertThat(rolled.directExtrasCarried).isEqualTo(0L)
        assertThat(rolled.directTextsCarried).isEqualTo(0L)
        assertThat(rolled.directConnectedMinutes).isEqualTo(0L)
        assertThat(rolled.fallbackExtrasSuppressed).isEqualTo(0L)
    }

    @Test
    fun `pre-direct counter file loads direct buckets as zero`() {
        File(dir, "counter.tsv").writeText(
            "month\t2026-12\n" +
                "resetDay\t1\n" +
                "cycleStart\t2026-12-01\n" +
                "internal\t4\n" +
                "internalKind\tPRESENCE\t4\n",
        )
        val snapshot = counter { LocalDate.of(2026, 12, 16) }.snapshot()
        assertThat(snapshot.internalSegments).isEqualTo(4L)
        assertThat(snapshot.directSetupSmsSegments).isEqualTo(0L)
        assertThat(snapshot.directExtrasCarried).isEqualTo(0L)
        assertThat(snapshot.directTextsCarried).isEqualTo(0L)
        assertThat(snapshot.directConnectedMinutes).isEqualTo(0L)
        assertThat(snapshot.fallbackExtrasSmsSegments).isEqualTo(0L)
        assertThat(snapshot.fallbackExtrasSuppressed).isEqualTo(0L)
    }
}
