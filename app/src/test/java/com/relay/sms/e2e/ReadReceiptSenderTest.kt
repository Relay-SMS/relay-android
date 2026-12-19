/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 68 — read receipts (send side): one 14-byte receipt
 * per send, on the handshake port, under its own kind — and
 * the radio's verdict comes back unchanged.
 *
 * Round 69 — groups: one 30-byte group receipt per member, on
 * the same port and kind, carrying the group id the members
 * derive — and the 1:1 send above is unchanged (same frame,
 * same path).
 */
class ReadReceiptSenderTest {

    private val address = "+33612345678"
    private val readUpToMs = 1_800_000_000_000L

    private fun senderWithGroups(
        sender: RecordingDataSmsSender,
        fullMembers: List<String>? = null,
    ): ReadReceiptSender {
        val groupSessions = mockk<E2eGroupSessionManager>(relaxed = true)
        coEvery { groupSessions.resolveMemberList(any()) } returns fullMembers
        return ReadReceiptSender(sender, groupSessions)
    }

    @Test
    fun `a receipt sends a read-receipt packet on the handshake port`() {
        val sender = RecordingDataSmsSender()
        val receipts = senderWithGroups(sender)

        assertThat(receipts.sendReadReceipt(address, subId = 3, readUpToMs)).isTrue()
        assertThat(sender.sent).hasSize(1)
        val sent = sender.sent.single()
        assertThat(sent.address).isEqualTo(address)
        assertThat(sent.subId).isEqualTo(3)
        assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(sent.kind).isEqualTo(DataSmsKind.READ_RECEIPT)
        assertThat(ReadReceiptPacket.decode(sent.data)).isEqualTo(readUpToMs)
        assertThat(sent.data).hasLength(ReadReceiptPacket.READ_RECEIPT_SIZE)
    }

    @Test
    fun `a refused send returns false`() {
        val sender = RecordingDataSmsSender(result = false)
        val receipts = senderWithGroups(sender)

        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs)).isFalse()
        // The attempt was still recorded by the fake: the caller
        // decides what a refused send means (the ViewModel leaves
        // its watermark unrecorded, so the next mark-read retries).
        assertThat(sender.sent).hasSize(1)
    }

    @Test
    fun `a group receipt sends one group packet per member`() = runTest {
        val sender = RecordingDataSmsSender()
        val members = listOf("+33612345678", "+33687654321")
        val full = members + "+33600000000"
        val receipts = senderWithGroups(sender, fullMembers = full)
        val expectedGroupId = E2eGroupWireFormat.deriveGroupIdHex(full)

        assertThat(receipts.sendGroupReadReceipt(members, subId = 3, readUpToMs)).isTrue()
        assertThat(sender.sent).hasSize(2)
        for ((index, sent) in sender.sent.withIndex()) {
            assertThat(sent.address).isEqualTo(members[index])
            assertThat(sent.subId).isEqualTo(3)
            assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
            assertThat(sent.kind).isEqualTo(DataSmsKind.READ_RECEIPT)
            val decoded = GroupReadReceiptPacket.decode(sent.data)
            assertThat(decoded?.groupIdHex).isEqualTo(expectedGroupId)
            assertThat(decoded?.readUpToMs).isEqualTo(readUpToMs)
        }
    }

    @Test
    fun `a group receipt is not a 1-1 receipt frame`() = runTest {
        val sender = RecordingDataSmsSender()
        val members = listOf("+33612345678", "+33687654321")
        val receipts = senderWithGroups(sender, fullMembers = members + "+33600000000")

        receipts.sendGroupReadReceipt(members, subId = null, readUpToMs)

        assertThat(sender.sent).hasSize(2)
        for (sent in sender.sent) {
            // The 1:1 decoder must not mistake the group frame
            // for a 1:1 receipt — the frames stay disjoint.
            assertThat(ReadReceiptPacket.decode(sent.data)).isNull()
        }
    }

    @Test
    fun `a group receipt to no members sends nothing`() = runTest {
        val sender = RecordingDataSmsSender()
        val receipts = senderWithGroups(sender, fullMembers = listOf("+33600000000"))

        assertThat(receipts.sendGroupReadReceipt(emptyList(), subId = null, readUpToMs)).isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `a group receipt with an unresolvable member list sends nothing`() = runTest {
        val sender = RecordingDataSmsSender()
        val receipts = senderWithGroups(sender, fullMembers = null)

        assertThat(
            receipts.sendGroupReadReceipt(listOf(address), subId = null, readUpToMs),
        ).isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `a group receipt refused for every member returns false`() = runTest {
        val sender = RecordingDataSmsSender(result = false)
        val members = listOf("+33612345678", "+33687654321")
        val receipts = senderWithGroups(sender, fullMembers = members + "+33600000000")

        assertThat(receipts.sendGroupReadReceipt(members, subId = null, readUpToMs)).isFalse()
        // The attempts were still recorded by the fake: the
        // caller leaves its watermark unrecorded, so the next
        // mark-read retries.
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `a duplicate receipt spends no segment, however much later`() {
        val sender = RecordingDataSmsSender()
        val receipts = senderWithGroups(sender)
        var now = 1_000_000L
        receipts.nowMs = { now }

        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs)).isTrue()
        // Reopening the thread (fresh ViewModel watermark) and a
        // linked device asking the hub again both land here.
        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs)).isTrue()
        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs - 1)).isTrue()
        assertThat(sender.sent).hasSize(1)

        // A newer watermark always goes out at once.
        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs + 1)).isTrue()
        assertThat(sender.sent).hasSize(2)

        // Hours later the same watermark still spends nothing:
        // re-opening an already-read thread is VIEWING alone.
        now += 24 * 60 * 60_000L
        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs + 1)).isTrue()
        assertThat(sender.sent).hasSize(2)

        // The boot answer (peer explicitly asked after a
        // restart) is the one forced re-send.
        assertThat(
            receipts.sendReadReceipt(address, subId = null, readUpToMs + 1, force = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(3)
    }

    @Test
    fun `duplicate receipt dedupe survives a restart`() {
        val file = java.io.File(
            java.nio.file.Files.createTempDirectory("receipt-clock").toFile(),
            "clock.txt",
        )
        val sender = RecordingDataSmsSender()
        val now = 1_000_000L
        val first = ReadReceiptSender(
            sender,
            mockk(relaxed = true),
            signalClock = AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(first.sendReadReceipt(address, subId = null, readUpToMs)).isTrue()
        val restarted = ReadReceiptSender(
            sender,
            mockk(relaxed = true),
            signalClock = AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(restarted.sendReadReceipt(address, subId = null, readUpToMs)).isTrue()
        assertThat(sender.sent).hasSize(1)
    }

    @Test
    fun `a duplicate group receipt spends no segment per member`() = runTest {
        val sender = RecordingDataSmsSender()
        val members = listOf("+33612345678", "+33687654321")
        val receipts = senderWithGroups(sender, fullMembers = members + "+33600000000")

        assertThat(receipts.sendGroupReadReceipt(members, subId = null, readUpToMs)).isTrue()
        assertThat(receipts.sendGroupReadReceipt(members, subId = null, readUpToMs)).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `an id receipt is not suppressed by an earlier legacy watermark receipt`() {
        val sender = RecordingDataSmsSender()
        val receipts = senderWithGroups(sender)
        val messageId = "123e4567-e89b-12d3-a456-426614174000"

        // Legacy receipt for this watermark already went out and
        // marked nothing (carrier-second vs exact-millis miss).
        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs)).isTrue()
        assertThat(
            receipts.sendReadReceipt(
                address,
                subId = null,
                readUpToMs,
                e2eMessageId = messageId,
            ),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
        val decoded = ReadReceiptPacket.decodePacket(sender.sent[1].data)
        assertThat(decoded?.readUpToMs).isEqualTo(readUpToMs)
        assertThat(decoded?.e2eMessageId).isEqualTo(messageId)
        assertThat(sender.sent[1].data).hasLength(ReadReceiptPacket.READ_RECEIPT_ID_SIZE)

        // The same ID receipt again spends nothing.
        assertThat(
            receipts.sendReadReceipt(
                address,
                subId = null,
                readUpToMs,
                e2eMessageId = messageId,
            ),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
    }
}
