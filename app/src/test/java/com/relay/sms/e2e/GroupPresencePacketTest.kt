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
 * Round 72 — group presence (wire format): a 23-byte frame —
 * header, 16-byte group id, state byte — that decodes back to
 * the same group and viewing state, and never collides with the
 * 7-byte 1:1 presence packet: the two types are disjoint, so a
 * 1:1 peer parses old frames exactly as before and a group
 * frame is never mistaken for one.
 */
class GroupPresencePacketTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    @Test
    fun `encode then decode round-trips the group id and viewing state`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        assertThat(bytes.size).isEqualTo(GroupPresencePacket.GROUP_PRESENCE_V2_SIZE)
        val decoded = GroupPresencePacket.decode(bytes)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.viewing).isTrue()

        val stopped = GroupPresencePacket.decode(
            GroupPresencePacket.encode(groupIdHex, viewing = false),
        )
        assertThat(stopped?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(stopped?.viewing).isFalse()
    }

    @Test
    fun `the frame is 47 bytes with the group type byte`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        assertThat(bytes.size).isEqualTo(47)
        assertThat(bytes[4]).isEqualTo(0x02.toByte())
        assertThat(bytes[5]).isEqualTo(GroupPresencePacket.TYPE_GROUP_PRESENCE)
        assertThat(bytes[5]).isEqualTo(0x0C.toByte())
    }

    @Test
    fun `a 1-1 presence packet is not a group presence packet`() {
        val bytes = PresencePacket.encode(viewing = true)
        assertThat(GroupPresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group presence packet is not a 1-1 presence packet`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        assertThat(PresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group presence packet is not a group typing or boot status packet`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        assertThat(E2eHandshake.decode(bytes)).isNull()
        assertThat(GroupBootStatusRequestPacket.decode(bytes)).isNull()
        assertThat(GroupReadReceiptPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a truncated or extended frame does not decode`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        assertThat(GroupPresencePacket.decode(bytes.copyOfRange(0, 46))).isNull()
        assertThat(GroupPresencePacket.decode(bytes + 0x00)).isNull()
    }

    @Test
    fun `a wrong magic, version or type does not decode`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        val badMagic = bytes.copyOf().also { it[0] = 0x00 }
        assertThat(GroupPresencePacket.decode(badMagic)).isNull()
        val badVersion = bytes.copyOf().also { it[4] = 0x03 }
        assertThat(GroupPresencePacket.decode(badVersion)).isNull()
        val badType = bytes.copyOf().also { it[5] = 0x06 }
        assertThat(GroupPresencePacket.decode(badType)).isNull()
    }

    @Test
    fun `a v2 packet carries state read watermark and message id`() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        val bytes = GroupPresencePacket.encode(
            groupIdHex,
            PresenceSignal(PresenceState.ViewingScrolled, 1_800_000_000_000L, id),
        )
        assertThat(bytes[22]).isEqualTo(0x02.toByte())
        val decoded = GroupPresencePacket.decode(bytes)
        assertThat(decoded?.state).isEqualTo(PresenceState.ViewingScrolled)
        assertThat(decoded?.readUpToMs).isEqualTo(1_800_000_000_000L)
        assertThat(decoded?.e2eMessageId).isEqualTo(id)
    }

    @Test
    fun `a legacy 23-byte packet decodes with no claim`() {
        val legacy = ByteArray(23)
        byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01, 0x0C).copyInto(legacy, 0)
        for (i in 0 until 16) {
            legacy[6 + i] = groupIdHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        legacy[22] = 0x01
        val decoded = GroupPresencePacket.decode(legacy)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.state).isEqualTo(PresenceState.ViewingBottom)
        assertThat(decoded?.readUpToMs).isEqualTo(0L)
        assertThat(decoded?.e2eMessageId).isNull()
    }

    @Test
    fun `an unknown state byte decodes as away`() {
        val bytes = GroupPresencePacket.encode(groupIdHex, viewing = true)
        val future = bytes.copyOf().also { it[22] = 0x09 }
        assertThat(GroupPresencePacket.decode(future)?.viewing).isFalse()
        assertThat(GroupPresencePacket.decode(future)?.state)
            .isEqualTo(PresenceState.Away)
    }

    @Test
    fun `a malformed group id is rejected at encode`() {
        assertThrows<IllegalArgumentException> {
            GroupPresencePacket.encode("not-hex", viewing = true)
        }
        assertThrows<IllegalArgumentException> {
            GroupPresencePacket.encode("0123456789abcdef", viewing = true)
        }
    }

    @Test
    fun `decode never throws on garbage`() {
        assertThat(GroupPresencePacket.decode(ByteArray(0))).isNull()
        assertThat(GroupPresencePacket.decode(ByteArray(47))).isNull()
        assertThat(GroupPresencePacket.decode(ByteArray(100) { 0xFF.toByte() })).isNull()
    }
}
