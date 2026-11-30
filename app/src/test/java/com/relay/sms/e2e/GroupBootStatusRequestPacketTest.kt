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
 * Round 71 — group boot status check (wire format): a 23-byte
 * frame — header, 16-byte group id, flags byte — that decodes
 * back to the same group and flags, and never collides with the
 * 7-byte 1:1 request: the two types are disjoint, so a 1:1 peer
 * parses old frames exactly as before and a group frame is never
 * mistaken for one.
 */
class GroupBootStatusRequestPacketTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    @Test
    fun `encode then decode round-trips the group id and flags`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        assertThat(bytes.size).isEqualTo(GroupBootStatusRequestPacket.GROUP_BOOT_STATUS_REQUEST_SIZE)
        val decoded = GroupBootStatusRequestPacket.decode(bytes)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.presenceRequested).isTrue()
        assertThat(decoded?.readRequested).isTrue()
    }

    @Test
    fun `the frame is 23 bytes with the group type byte`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, false)
        assertThat(bytes.size).isEqualTo(23)
        assertThat(bytes[5]).isEqualTo(GroupBootStatusRequestPacket.TYPE_GROUP_BOOT_STATUS_REQUEST)
        assertThat(bytes[5]).isEqualTo(0x0A.toByte())
    }

    @Test
    fun `each flag combination round-trips`() {
        val presenceOnly = GroupBootStatusRequestPacket.decode(
            GroupBootStatusRequestPacket.encode(groupIdHex, true, false),
        )
        assertThat(presenceOnly?.presenceRequested).isTrue()
        assertThat(presenceOnly?.readRequested).isFalse()
        val readOnly = GroupBootStatusRequestPacket.decode(
            GroupBootStatusRequestPacket.encode(groupIdHex, false, true),
        )
        assertThat(readOnly?.presenceRequested).isFalse()
        assertThat(readOnly?.readRequested).isTrue()
    }

    @Test
    fun `a 1-1 status request is not a group request`() {
        val bytes = BootStatusRequestPacket.encode(presenceRequested = true, readRequested = true)
        assertThat(GroupBootStatusRequestPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group request is not a 1-1 request`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        assertThat(BootStatusRequestPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group frame is not a group receipt or a presence packet`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        assertThat(GroupReadReceiptPacket.decode(bytes)).isNull()
        assertThat(PresencePacket.decode(bytes)).isNull()
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `a truncated or extended frame does not decode`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        assertThat(GroupBootStatusRequestPacket.decode(bytes.copyOf(22))).isNull()
        assertThat(GroupBootStatusRequestPacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `a wrong magic or version does not decode`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        bytes[0] = 0x00
        assertThat(GroupBootStatusRequestPacket.decode(bytes)).isNull()
        val versioned = GroupBootStatusRequestPacket.encode(groupIdHex, true, true)
        versioned[4] = 0x02
        assertThat(GroupBootStatusRequestPacket.decode(versioned)).isNull()
    }

    @Test
    fun `an empty input does not decode`() {
        assertThat(GroupBootStatusRequestPacket.decode(ByteArray(0))).isNull()
    }

    @Test
    fun `unknown flag bits are ignored`() {
        val bytes = GroupBootStatusRequestPacket.encode(groupIdHex, true, false)
        bytes[22] = 0x05
        val decoded = GroupBootStatusRequestPacket.decode(bytes)
        assertThat(decoded?.presenceRequested).isTrue()
        assertThat(decoded?.readRequested).isFalse()
    }

    @Test
    fun `encode rejects a malformed group id`() {
        assertThrows<IllegalArgumentException> {
            GroupBootStatusRequestPacket.encode("not-a-group-id", true, true)
        }
        assertThrows<IllegalArgumentException> {
            GroupBootStatusRequestPacket.encode("0123456789abcdef", true, true)
        }
    }

    @Test
    fun `encode rejects a request that asks for nothing`() {
        assertThrows<IllegalArgumentException> {
            GroupBootStatusRequestPacket.encode(groupIdHex, false, false)
        }
    }
}
