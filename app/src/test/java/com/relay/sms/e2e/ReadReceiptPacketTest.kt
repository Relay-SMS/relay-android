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
 * Round 68 — read receipts: the packet codec. The 14-byte
 * frame round-trips its "read up to" timestamp, and anything
 * that is not a read receipt decodes to null — the handler
 * falls through to the presence / handshake decode for those.
 */
class ReadReceiptPacketTest {

    @Test
    fun `a receipt round-trips its timestamp`() {
        val readUpToMs = 1_800_000_000_000L
        val bytes = ReadReceiptPacket.encode(readUpToMs)
        assertThat(bytes.size).isEqualTo(ReadReceiptPacket.READ_RECEIPT_SIZE)
        assertThat(ReadReceiptPacket.decode(bytes)).isEqualTo(readUpToMs)
    }

    @Test
    fun `a zero timestamp round-trips`() {
        assertThat(ReadReceiptPacket.decode(ReadReceiptPacket.encode(0L))).isEqualTo(0L)
    }

    @Test
    fun `the type byte is 0x07`() {
        val bytes = ReadReceiptPacket.encode(1_800_000_000_000L)
        assertThat(bytes[5]).isEqualTo(0x07.toByte())
    }

    @Test
    fun `a presence packet is not a read receipt`() {
        assertThat(ReadReceiptPacket.decode(PresencePacket.encode(viewing = true))).isNull()
    }

    @Test
    fun `a typing packet is not a read receipt`() {
        assertThat(ReadReceiptPacket.decode(E2eHandshake.encodeTyping(typing = true))).isNull()
    }

    @Test
    fun `a probe packet is not a read receipt`() {
        val keys = ByteArray(32) { 1 }
        assertThat(ReadReceiptPacket.decode(E2eHandshake.encodeProbe(keys, keys))).isNull()
    }

    @Test
    fun `the wrong length is not a read receipt`() {
        val bytes = ReadReceiptPacket.encode(1_800_000_000_000L)
        assertThat(ReadReceiptPacket.decode(bytes.copyOf(13))).isNull()
        assertThat(ReadReceiptPacket.decode(bytes + 0x00.toByte())).isNull()
        // V2 (with message id): truncated, extended, and a v1
        // version byte stretched to the v2 length are all null,
        // never a throw on the truncated timestamp read.
        val withId = ReadReceiptPacket.encode(
            1_800_000_000_000L,
            "123e4567-e89b-12d3-a456-426614174000",
        )
        assertThat(withId.size).isEqualTo(ReadReceiptPacket.READ_RECEIPT_ID_SIZE)
        assertThat(ReadReceiptPacket.decodePacket(withId.copyOf(29))).isNull()
        assertThat(ReadReceiptPacket.decodePacket(withId + 0x00.toByte())).isNull()
        assertThat(ReadReceiptPacket.decodePacket(bytes.copyOf(30))).isNull()
    }

    @Test
    fun `bad magic is not a read receipt`() {
        val bytes = ReadReceiptPacket.encode(1_800_000_000_000L)
        bytes[0] = 0x00
        assertThat(ReadReceiptPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a bad version is not a read receipt`() {
        val bytes = ReadReceiptPacket.encode(1_800_000_000_000L)
        bytes[4] = 0x02
        assertThat(ReadReceiptPacket.decode(bytes)).isNull()
    }

    @Test
    fun `an empty byte array is not a read receipt`() {
        assertThat(ReadReceiptPacket.decode(ByteArray(0))).isNull()
    }
}
