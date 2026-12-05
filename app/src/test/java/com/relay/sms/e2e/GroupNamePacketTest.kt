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
 * Round 71 — group name sync (wire format): a variable-length
 * frame — header, 16-byte group id, 8-byte timestamp, one
 * name-length byte, and the name as UTF-8 — that decodes back
 * to the same group, time, and name, never collides with any
 * fixed-size frame (its `0x0B` type is disjoint from every
 * other type), and caps at one data-SMS segment (140 bytes).
 */
class GroupNamePacketTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"
    private val updatedAtMs = 1_800_000_000_000L

    @Test
    fun `encode then decode round-trips the group id timestamp and name`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        assertThat(bytes.size).isEqualTo(31 + "Family".length)
        val decoded = GroupNamePacket.decode(bytes)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.updatedAtMs).isEqualTo(updatedAtMs)
        assertThat(decoded?.name).isEqualTo("Family")
    }

    @Test
    fun `the frame carries the group-name type byte`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        assertThat(bytes[5]).isEqualTo(GroupNamePacket.TYPE_GROUP_NAME)
        assertThat(bytes[5]).isEqualTo(0x0B.toByte())
    }

    @Test
    fun `an empty name round-trips as a cleared name`() {
        val decoded = GroupNamePacket.decode(GroupNamePacket.encode(groupIdHex, null, updatedAtMs))
        assertThat(decoded?.name).isNull()
        val blank = GroupNamePacket.decode(GroupNamePacket.encode(groupIdHex, "", updatedAtMs))
        assertThat(blank?.name).isNull()
    }

    @Test
    fun `a multi-byte name round-trips`() {
        val name = "Famille 🏔️ rando"
        val decoded = GroupNamePacket.decode(GroupNamePacket.encode(groupIdHex, name, updatedAtMs))
        assertThat(decoded?.name).isEqualTo(name)
    }

    @Test
    fun `a name over 102 utf-8 bytes truncates on a character boundary`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "😀".repeat(40), updatedAtMs)
        // 25 emoji is the most that fits on a character boundary
        // (25 × 4 = 100 of the 102 wire name bytes — 102 is not a
        // multiple of 4, so the packet is 131 bytes, within the
        // 133-byte data-SMS segment: the name field is variable-length, never
        // padded). The decode assertion is the real lock; the size
        // assertion pins the no-padding rule.
        assertThat(bytes.size).isEqualTo(GroupNamePacket.MIN_PACKET_BYTES + 25 * 4)
        val decoded = GroupNamePacket.decode(bytes)
        assertThat(decoded?.name).isEqualTo("😀".repeat(25))
    }

    @Test
    fun `a group frame is not any other packet`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        assertThat(PresencePacket.decode(bytes)).isNull()
        assertThat(ReadReceiptPacket.decode(bytes)).isNull()
        assertThat(GroupReadReceiptPacket.decode(bytes)).isNull()
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `no other packet decodes as a group name`() {
        assertThat(GroupNamePacket.decode(PresencePacket.encode(true))).isNull()
        assertThat(GroupNamePacket.decode(ReadReceiptPacket.encode(updatedAtMs))).isNull()
        assertThat(
            GroupNamePacket.decode(GroupReadReceiptPacket.encode(groupIdHex, updatedAtMs)),
        ).isNull()
        assertThat(GroupNamePacket.decode(E2eHandshake.encodeTyping(true))).isNull()
    }

    @Test
    fun `a truncated or extended frame does not decode`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        assertThat(GroupNamePacket.decode(bytes.copyOf(30))).isNull()
        assertThat(GroupNamePacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `a wrong name length does not decode`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        bytes[30] = 0x07
        assertThat(GroupNamePacket.decode(bytes)).isNull()
    }

    @Test
    fun `a wrong magic or version does not decode`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        bytes[0] = 0x00
        assertThat(GroupNamePacket.decode(bytes)).isNull()
        val versioned = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        versioned[4] = 0x02
        assertThat(GroupNamePacket.decode(versioned)).isNull()
    }

    @Test
    fun `invalid utf-8 in the name does not decode`() {
        val bytes = GroupNamePacket.encode(groupIdHex, "Family", updatedAtMs)
        // 0xFF is never valid UTF-8: the strict decode rejects it.
        bytes[bytes.size - 1] = 0xFF.toByte()
        assertThat(GroupNamePacket.decode(bytes)).isNull()
    }

    @Test
    fun `an empty input does not decode`() {
        assertThat(GroupNamePacket.decode(ByteArray(0))).isNull()
    }

    @Test
    fun `encode rejects a malformed group id`() {
        assertThrows<IllegalArgumentException> {
            GroupNamePacket.encode("not-a-group-id", "Family", updatedAtMs)
        }
        assertThrows<IllegalArgumentException> {
            GroupNamePacket.encode("0123456789abcdef", "Family", updatedAtMs)
        }
    }
}
