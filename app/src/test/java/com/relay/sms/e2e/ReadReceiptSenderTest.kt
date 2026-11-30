/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 68 — read receipts (send side): one 14-byte receipt
 * per send, on the handshake port, under its own kind — and
 * the radio's verdict comes back unchanged.
 */
class ReadReceiptSenderTest {

    private val address = "+33612345678"
    private val readUpToMs = 1_800_000_000_000L

    @Test
    fun `a receipt sends a read-receipt packet on the handshake port`() {
        val sender = RecordingDataSmsSender()
        val receipts = ReadReceiptSender(sender)

        assertThat(receipts.sendReadReceipt(address, subId = 3, readUpToMs)).isTrue()
        assertThat(sender.sent).hasSize(1)
        val sent = sender.sent.single()
        assertThat(sent.address).isEqualTo(address)
        assertThat(sent.subId).isEqualTo(3)
        assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(sent.kind).isEqualTo(DataSmsKind.READ_RECEIPT)
        assertThat(ReadReceiptPacket.decode(sent.data)).isEqualTo(readUpToMs)
    }

    @Test
    fun `a refused send returns false`() {
        val sender = RecordingDataSmsSender(result = false)
        val receipts = ReadReceiptSender(sender)

        assertThat(receipts.sendReadReceipt(address, subId = null, readUpToMs)).isFalse()
        // The attempt was still recorded by the fake: the caller
        // decides what a refused send means (the ViewModel leaves
        // its watermark unrecorded, so the next mark-read retries).
        assertThat(sender.sent).hasSize(1)
    }
}
