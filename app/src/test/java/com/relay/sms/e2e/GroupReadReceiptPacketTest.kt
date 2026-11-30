/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Round 69 — group read receipts (wire format): a 30-byte
 * frame — header, 16-byte group id, 8-byte "read up to"
 * timestamp — that decodes back to the same group and time,
 * and never collides with the 14-byte 1:1 frame: the two
 * types are disjoint, so a 1:1 peer parses old frames exactly
 * as before and a group frame is never mistaken for one.
 */
class GroupReadReceiptPacketTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"
    private val readUpToMs = 1_800_000_000_000L

    @Test
    fun `encode then decode round-trips the group id and timestamp`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        assertThat(bytes.size).isEqualTo(GroupReadReceiptPacket.GROUP_READ_RECEIPT_SIZE)
        val decoded = GroupReadReceiptPacket.decode(bytes)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.readUpToMs).isEqualTo(readUpToMs)
    }

    @Test
    fun `the frame is 30 bytes with the group type byte`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        assertThat(bytes.size).isEqualTo(30)
        assertThat(bytes[5]).isEqualTo(GroupReadReceiptPacket.TYPE_GROUP_READ_RECEIPT)
        assertThat(bytes[5]).isEqualTo(0x08.toByte())
    }

    @Test
    fun `a zero timestamp round-trips`() {
        val decoded = GroupReadReceiptPacket.decode(GroupReadReceiptPacket.encode(groupIdHex, 0L))
        assertThat(decoded?.readUpToMs).isEqualTo(0L)
    }

    @Test
    fun `a 1-1 receipt frame is not a group receipt`() {
        assertThat(GroupReadReceiptPacket.decode(ReadReceiptPacket.encode(readUpToMs))).isNull()
    }

    @Test
    fun `a group frame is not a 1-1 receipt`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        assertThat(ReadReceiptPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group frame is not a presence or typing packet`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        assertThat(PresencePacket.decode(bytes)).isNull()
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `a truncated or extended frame does not decode`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        assertThat(GroupReadReceiptPacket.decode(bytes.copyOf(29))).isNull()
        assertThat(GroupReadReceiptPacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `a wrong magic or version does not decode`() {
        val bytes = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        bytes[0] = 0x00
        assertThat(GroupReadReceiptPacket.decode(bytes)).isNull()
        val versioned = GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)
        versioned[4] = 0x02
        assertThat(GroupReadReceiptPacket.decode(versioned)).isNull()
    }

    @Test
    fun `an empty input does not decode`() {
        assertThat(GroupReadReceiptPacket.decode(ByteArray(0))).isNull()
    }

    @Test
    fun `encode rejects a malformed group id`() {
        assertThrows<IllegalArgumentException> {
            GroupReadReceiptPacket.encode("not-a-group-id", readUpToMs)
        }
        assertThrows<IllegalArgumentException> {
            GroupReadReceiptPacket.encode("0123456789abcdef", readUpToMs)
        }
    }
}
