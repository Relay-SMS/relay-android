/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test
import java.util.Calendar

/**
 * Feedback round 4 — the timestamp rule is one timestamp per same-sender run,
 * on its LAST message, and the delivery status is shown independently of the
 * timestamp, on the last outgoing message of a run.
 *
 * Covers: 3-message same-sender burst → time only on the last; sender change →
 * time on the reply; alternating senders → time on each; a wait over a minute
 * or a day change splits the run (a wait within a minute does not — the burst
 * still shows one timestamp, on its last message); status only on the last
 * outgoing message of a run.
 * Round 73: in a group, a sender change among consecutive incoming messages
 * ends the run (each sender's last bubble gets its time); the same number in
 * +1 / no-+1 form is one sender.
 */
class ThreadTimestampRuleTest {

    private fun msg(
        id: Long,
        date: Long,
        outgoing: Boolean,
        address: String = if (outgoing) "me" else "+33612345678",
    ) = Message(
        id = id,
        conversationId = 1L,
        address = address,
        body = "msg $id",
        type = Message.Type.SMS,
        direction = if (outgoing) Message.Direction.OUTGOING else Message.Direction.INCOMING,
        date = date,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.SENT,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
    )

    /** Wall-clock millis for [hour]:[minute]:[second] today (+ [dayOffset] days). */
    private fun at(hour: Int, minute: Int, second: Int = 0, dayOffset: Int = 0): Long =
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DATE, dayOffset)
        }.timeInMillis

    @Test
    fun `three-message same-sender burst shows time only on the last`() {
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 21_000L, outgoing = true)
        val m3 = msg(3, date = 41_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, null)).isTrue()
    }

    @Test
    fun `texting waiting texting again within a minute is one run`() {
        // Kristin's scenario: text, wait, text, wait, text — all within about a
        // minute, same sender, no reply in between → exactly one timestamp, on
        // the last message. The waits do not split the run.
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 25_000L, outgoing = true)
        val m3 = msg(3, date = 50_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, null)).isTrue()
    }

    @Test
    fun `a wait over a minute splits the run`() {
        // The round-4 "waits do NOT split a run" rule is gone: a
        // gap past BURST_GAP_MS (60s) ends the run, so the earlier
        // message shows its own time.
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 62_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isTrue()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `a wait of exactly a minute does not split the run`() {
        // Boundary: the join rule is `gap > 60_000L` splits, so a
        // gap of exactly 60s still joins — the burst keeps one
        // timestamp, on its last message.
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 61_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `a day change splits the run even within a minute`() {
        // 23:59:30 → 00:00:30 next day is exactly 60s, so the gap
        // alone would NOT split — the day change does.
        val m1 = msg(1, date = at(23, 59, 30), outgoing = true)
        val m2 = msg(2, date = at(0, 0, 30, dayOffset = 1), outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isTrue()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `Kristins evening of outgoing messages shows a time on each`() {
        // Her report: outgoing messages at 6:50, 7:40, 7:42, 11:01
        // and 11:24 PM plus "Dnend" at 9:30 PM showed a time only
        // on the last — the whole evening was one run under the
        // old direction-only rule. Every gap here is past a minute,
        // so each message now ends its run and shows its time.
        val evening = listOf(
            msg(1, date = at(18, 50), outgoing = true),
            msg(2, date = at(19, 40), outgoing = true),
            msg(3, date = at(19, 42), outgoing = true),
            msg(4, date = at(21, 30), outgoing = true),
            msg(5, date = at(23, 1), outgoing = true),
            msg(6, date = at(23, 24), outgoing = true),
        )
        evening.forEachIndexed { index, message ->
            assertThat(isLastOfSenderRun(message, evening.getOrNull(index + 1))).isTrue()
        }
    }

    @Test
    fun `a message followed within a minute still shows no time`() {
        // "Sndjdk": followed 30s later by another message from the
        // same sender, so it is mid-run and shows no time — only
        // the last message of the burst does.
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 31_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `sender change shows time on the reply`() {
        val mine = msg(1, date = 1_000L, outgoing = true)
        val theirs = msg(2, date = 2_000L, outgoing = false)
        val mineAgain = msg(3, date = 3_000L, outgoing = true)
        assertThat(isLastOfSenderRun(mine, theirs)).isTrue()
        assertThat(isLastOfSenderRun(theirs, mineAgain)).isTrue()
        assertThat(isLastOfSenderRun(mineAgain, null)).isTrue()
    }

    @Test
    fun `alternating senders show time on every message`() {
        val messages = listOf(
            msg(1, date = 1_000L, outgoing = true),
            msg(2, date = 2_000L, outgoing = false),
            msg(3, date = 3_000L, outgoing = true),
            msg(4, date = 4_000L, outgoing = false),
        )
        messages.forEachIndexed { index, message ->
            assertThat(isLastOfSenderRun(message, messages.getOrNull(index + 1))).isTrue()
        }
    }

    @Test
    fun `status shows only on the last outgoing message of a run`() {
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 2_000L, outgoing = true)
        val m3 = msg(3, date = 3_000L, outgoing = true)
        val reply = msg(4, date = 4_000L, outgoing = false)
        assertThat(isLastOutgoingOfRun(m1, m2)).isFalse()
        assertThat(isLastOutgoingOfRun(m2, m3)).isFalse()
        assertThat(isLastOutgoingOfRun(m3, reply)).isTrue()
        assertThat(isLastOutgoingOfRun(m3, null)).isTrue()
        // Incoming messages never carry a delivery status.
        assertThat(isLastOutgoingOfRun(reply, null)).isFalse()
        assertThat(isLastOutgoingOfRun(reply, m1)).isFalse()
    }

    @Test
    fun `incoming messages from two people in a group end each others run`() {
        // Round 73 — Kristin: incoming group messages showed no timestamp at
        // all. The old direction-only rule merged consecutive incoming
        // messages from different people into one run, so only the very last
        // bubble got a time. Now the sender change ends the run, like the
        // group avatar rule ([isLastOfGroupSenderRun]).
        val marie = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val paul = msg(2, date = 2_000L, outgoing = false, address = "+33622222222")
        assertThat(isLastOfSenderRun(marie, paul)).isTrue()
        assertThat(isLastOfSenderRun(paul, null)).isTrue()
    }

    @Test
    fun `three back-to-back messages from one person in a group show time only on the last`() {
        // The run rule still holds within one sender: three in a row from the
        // same person → no timestamp or avatar except on the last one.
        val m1 = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val m2 = msg(2, date = 2_000L, outgoing = false, address = "+33611111111")
        val m3 = msg(3, date = 3_000L, outgoing = false, address = "+33611111111")
        val other = msg(4, date = 4_000L, outgoing = false, address = "+33622222222")
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, other)).isTrue()
        assertThat(isLastOfSenderRun(other, null)).isTrue()
    }

    @Test
    fun `same sender in plus-one and no-plus-one form is one run`() {
        val m1 = msg(1, date = 1_000L, outgoing = false, address = "+15551234567")
        val m2 = msg(2, date = 2_000L, outgoing = false, address = "5551234567")
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `group run ends on own reply and on end of thread`() {
        val theirs = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val mine = msg(2, date = 2_000L, outgoing = true)
        assertThat(isLastOfSenderRun(theirs, mine)).isTrue()
        assertThat(isLastOfSenderRun(mine, null)).isTrue()
        val only = msg(3, date = 3_000L, outgoing = false, address = "+33611111111")
        assertThat(isLastOfSenderRun(only, null)).isTrue()
    }

    @Test
    fun `photo stack followed by same-sender emoji leaves the time to the emoji`() {
        // Kristin 2026-12-02: a grouped-photo stack sent right
        // before a text/emoji from the same sender carried the
        // timestamp pill itself. The stack stands for its last
        // photo, judged against the message after the group.
        val photo1 = msg(1, date = at(19, 20), outgoing = false)
        val photo2 = msg(2, date = at(19, 20, 30), outgoing = false)
        val emoji = msg(3, date = at(19, 21), outgoing = false)
        val group = ImageGroup(key = 1L, members = listOf(photo1, photo2), imageCount = 2)
        assertThat(imageGroupShowTimestamp(group, emoji)).isFalse()
        assertThat(isLastOfSenderRun(emoji, null)).isTrue()
        // End of thread / another sender next: the stack keeps it.
        assertThat(imageGroupShowTimestamp(group, null)).isTrue()
        val other = msg(4, date = at(19, 21), outgoing = false, address = "+33699999999")
        assertThat(imageGroupShowTimestamp(group, other)).isTrue()
    }

    @Test
    fun `sent photo stack followed by own text leaves status to the text`() {
        val photo1 = msg(1, date = at(19, 20), outgoing = true)
        val photo2 = msg(2, date = at(19, 20, 30), outgoing = true)
        val text = msg(3, date = at(19, 21), outgoing = true)
        val group = ImageGroup(key = 1L, members = listOf(photo1, photo2), imageCount = 2)
        assertThat(imageGroupShowTimestamp(group, text)).isFalse()
        assertThat(imageGroupShowStatus(group, text)).isFalse()
        assertThat(imageGroupShowStatus(group, null)).isTrue()
    }

    @Test
    fun `expansion offset includes the bottom content padding`() {
        // Kristin 2026-12-03: omitting the composer reserve
        // flew the top photo behind the header by that amount.
        assertThat(
            expansionScrollOffsetPx(
                topBarHeightPx = 180,
                bottomContentPaddingPx = 270,
                leaderSizePx = 1100,
                viewportHeightPx = 2400,
            ),
        ).isEqualTo(180 + 270 + 1100 - 2400)
    }

    @Test
    fun `expansion leader top never puts the photo behind the header`() {
        // Kristin 2026-12-07: a group whose leader item held
        // only a day separator above the photo opened with
        // the photo up behind the header. Only the actual
        // pre-photo furniture may sit above the header.
        val topBar = 180
        val separatorOnly = 170
        // Item top far above the header: floor is header
        // minus the separator, so the photo lands at it.
        assertThat(
            expansionDesiredLeaderTopPx(-400, topBar, separatorOnly),
        ).isEqualTo(topBar - separatorOnly)
        // Photo already at the header: no excursion.
        assertThat(
            expansionDesiredLeaderTopPx(
                topBar - separatorOnly,
                topBar,
                separatorOnly,
            ),
        ).isEqualTo(topBar - separatorOnly)
        // Below the header: phase 1 slides it up to it.
        assertThat(
            expansionDesiredLeaderTopPx(900, topBar, separatorOnly),
        ).isEqualTo(topBar)
        // No furniture above the photo: item top at header.
        assertThat(
            expansionDesiredLeaderTopPx(-400, topBar, 0),
        ).isEqualTo(topBar)
        assertThat(
            expansionDesiredLeaderTopPx(null, topBar, separatorOnly),
        ).isEqualTo(topBar)
    }

    @Test
    fun `expansion offset grows one to one with the leader`() {
        // Kristin 2026-12-04: the first photo pins to the top
        // while the rest expand downward. Re-pinning from the
        // leader's measured size only holds the top still if
        // the offset tracks growth exactly, whatever the
        // group size — folded stack, 2, 9 or 16 photos.
        val tilePx = 850
        val folded = expansionScrollOffsetPx(180, 270, tilePx, 2400)
        for (photos in listOf(2, 9, 16)) {
            val expandedSize = tilePx * photos
            val expanded = expansionScrollOffsetPx(
                topBarHeightPx = 180,
                bottomContentPaddingPx = 270,
                leaderSizePx = expandedSize,
                viewportHeightPx = 2400,
            )
            assertThat(expanded - folded)
                .isEqualTo(expandedSize - tilePx)
            // The offset never reaches the item's own size:
            // the leader stays the first visible item with its
            // top under the header, never scrolled past into
            // the middle of the group.
            assertThat(expanded).isLessThan(expandedSize)
        }
        // Folded, the offset is negative: the stack slides UP
        // from the bottom-anchored start edge to the header.
        assertThat(folded).isLessThan(0)
    }

    @Test
    fun `expansion anchor re-pins only when the leader drifts`() {
        // Kristin 2026-12-07: a group SMS group jumped up
        // once fully expanded — the final growth below the
        // leader and the captions restoring after the
        // spill pushed it up after the old progress-only
        // anchor had already been cancelled. The anchor
        // now watches the leader's measured top through
        // the settle and re-pins on any drift.
        val desiredTop = 180
        // Pushed up by growth below: pin.
        assertThat(expansionAnchorNeedsPin(desiredTop - 42, desiredTop)).isTrue()
        // Slid down: pin back.
        assertThat(expansionAnchorNeedsPin(desiredTop + 42, desiredTop)).isTrue()
        // Already at the desired top: no pin, so the
        // correction terminates (E2E 1:1 stays untouched).
        assertThat(expansionAnchorNeedsPin(desiredTop, desiredTop)).isFalse()
        // Not laid out yet: nothing to pin.
        assertThat(expansionAnchorNeedsPin(null, desiredTop)).isFalse()
    }

    @Test
    fun `separate member leader keeps one pin offset through the spill`() {
        // Kristin 2026-12-05: an E2E HD group is separate
        // member items below a constant-height leader, unlike
        // a multi-photo MMS whose leader item grows. The pin
        // offset therefore never changes during the spill —
        // which is exactly why the anchor must REAPPLY it
        // every frame instead of skipping an unchanged
        // offset: member growth below still displaces the
        // leader up the reversed list.
        val leaderPx = 850
        val offsets = listOf(2, 3, 5).map {
            expansionScrollOffsetPx(180, 270, leaderPx, 2400)
        }
        assertThat(offsets.distinct()).hasSize(1)
    }
}
