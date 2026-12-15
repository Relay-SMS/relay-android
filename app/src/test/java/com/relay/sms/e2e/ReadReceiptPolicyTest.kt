/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * Round 70 — read receipts (Kristin's redesign): the policy
 * rules, both halves.
 *
 * (a) LIVE READ WHILE VIEWING: an outgoing encrypted delivered
 * message with no durable read time shows "Read" while the peer
 * is viewing and the toggle is on — and only then. A plain
 * message, an incoming message, a message still sending, and a
 * message that already has a durable `readAt` never qualify,
 * and the toggle being off kills it even while the peer is
 * viewing.
 *
 * (b) LEAVE RECEIPT: the leave receipt goes out only when an
 * incoming message arrived after the last sent receipt — the
 * watermark alone cannot gate it, because it carries `now` and
 * so advances on every leave even when nothing arrived. The
 * bug scenario: the open receipt goes out, a message arrives
 * while the reader is already viewing, the reader leaves — the
 * leave receipt must cover the latecomer, and a second leave
 * with nothing new must send nothing.
 */
class ReadReceiptPolicyTest {

    private val now = 1_800_000_000_000L

    private fun message(
        direction: Message.Direction = Message.Direction.OUTGOING,
        status: Message.Status = Message.Status.DELIVERED,
        encrypted: Boolean = true,
        readAt: Long? = null,
        decryptFailed: Boolean = false,
        date: Long = now - 60_000L,
    ): Message = Message(
        id = 1L,
        conversationId = 7L,
        address = "+33612345678",
        body = "Ok cool",
        type = Message.Type.SMS,
        direction = direction,
        date = date,
        dateSent = date,
        read = false,
        starred = false,
        status = status,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
        encrypted = encrypted,
        readAt = readAt,
        decryptFailed = decryptFailed,
    )

    // (b) — the watermark.

    @Test fun `read up to is now when nothing is newer`() {
        assertThat(ReadReceiptPolicy.readUpToMs(now, now - 60_000L)).isEqualTo(now)
    }

    @Test fun `read up to is the newest incoming when the peer clock runs fast`() {
        assertThat(ReadReceiptPolicy.readUpToMs(now, now + 60_000L)).isEqualTo(now + 60_000L)
    }

    @Test fun `a higher watermark should send`() {
        assertThat(ReadReceiptPolicy.shouldSend(now + 1L, now)).isTrue()
    }

    @Test fun `an equal watermark should not send`() {
        assertThat(ReadReceiptPolicy.shouldSend(now, now)).isFalse()
    }

    @Test fun `an older watermark should not send`() {
        assertThat(ReadReceiptPolicy.shouldSend(now - 1L, now)).isFalse()
    }

    // (b) — the leave receipt gate.

    @Test fun `leave receipt covers a message that arrived while viewing`() {
        // The open receipt went out at `now`; the "Ok cool"
        // message arrived after it (dated later than the last
        // sent watermark) while the reader was already viewing.
        val lastSentUpToMs = now
        val newestIncomingMs = now + 5_000L
        assertThat(ReadReceiptPolicy.hasNewIncomingSince(newestIncomingMs, lastSentUpToMs)).isTrue()
    }

    @Test fun `leave receipt does not fire when nothing new arrived`() {
        // The open receipt already covered everything up to
        // `now`; leaving with no new incoming message sends
        // nothing — no duplicate receipt per leave.
        assertThat(ReadReceiptPolicy.hasNewIncomingSince(now - 60_000L, now)).isFalse()
    }

    @Test fun `leave receipt does not fire twice for the same message`() {
        // After the leave receipt goes out, the watermark covers
        // the latecomer — a second leave with nothing newer
        // sends nothing.
        val newestIncomingMs = now + 5_000L
        val lastSentUpToMs = now + 5_000L
        assertThat(ReadReceiptPolicy.hasNewIncomingSince(newestIncomingMs, lastSentUpToMs)).isFalse()
    }

    @Test fun `leave receipt fires again when a newer message arrives`() {
        val newestIncomingMs = now + 10_000L
        val lastSentUpToMs = now + 5_000L
        assertThat(ReadReceiptPolicy.hasNewIncomingSince(newestIncomingMs, lastSentUpToMs)).isTrue()
    }

    // (a) — the live-Read flag.

    @Test fun `live read is enabled while viewing with the toggle on`() {
        assertThat(ReadReceiptPolicy.liveReadEnabled(peerViewing = true, readReceiptsEnabled = true))
            .isTrue()
    }

    @Test fun `live read is disabled when the toggle is off even while viewing`() {
        assertThat(ReadReceiptPolicy.liveReadEnabled(peerViewing = true, readReceiptsEnabled = false))
            .isFalse()
    }

    @Test fun `live read is disabled when the peer is not viewing`() {
        assertThat(ReadReceiptPolicy.liveReadEnabled(peerViewing = false, readReceiptsEnabled = true))
            .isFalse()
    }

    // (a) — which messages show live Read.

    @Test fun `presence alone never shows Read - decryption is unproven`() {
        // Kristin 2026-12-15: Read showed for a missing /
        // undecryptable "hi" while the peer was viewing.
        assertThat(ReadReceiptPolicy.liveReadApplies(message(), peerViewingLiveRead = true)).isFalse()
    }

    @Test fun `watermark caps at newest readable incoming`() {
        val readable = message(
            direction = Message.Direction.INCOMING,
            date = now - 60_000L,
        )
        val failedHi = message(
            direction = Message.Direction.INCOMING,
            date = now,
            decryptFailed = true,
        )
        assertThat(
            ReadReceiptPolicy.readableWatermarkMs(listOf(readable, failedHi)),
        ).isEqualTo(now - 60_000L)
        assertThat(
            ReadReceiptPolicy.readableWatermarkMs(listOf(failedHi)),
        ).isEqualTo(0L)
        assertThat(ReadReceiptPolicy.readableWatermarkMs(emptyList<Message>())).isEqualTo(0L)
    }

    @Test fun `live Read does not apply when the peer is not viewing`() {
        assertThat(ReadReceiptPolicy.liveReadApplies(message(), peerViewingLiveRead = false)).isFalse()
    }

    @Test fun `plain message never shows live Read`() {
        assertThat(
            ReadReceiptPolicy.liveReadApplies(message(encrypted = false), peerViewingLiveRead = true),
        ).isFalse()
    }

    @Test fun `incoming message never shows live Read`() {
        assertThat(
            ReadReceiptPolicy.liveReadApplies(
                message(direction = Message.Direction.INCOMING),
                peerViewingLiveRead = true,
            ),
        ).isFalse()
    }

    @Test fun `message still sending never shows live Read`() {
        assertThat(
            ReadReceiptPolicy.liveReadApplies(message(status = Message.Status.SENT), peerViewingLiveRead = true),
        ).isFalse()
        assertThat(
            ReadReceiptPolicy.liveReadApplies(message(status = Message.Status.PENDING), peerViewingLiveRead = true),
        ).isFalse()
    }

    @Test fun `message with a durable read time keeps it instead of live Read`() {
        assertThat(
            ReadReceiptPolicy.liveReadApplies(message(readAt = now - 30_000L), peerViewingLiveRead = true),
        ).isFalse()
    }
}
