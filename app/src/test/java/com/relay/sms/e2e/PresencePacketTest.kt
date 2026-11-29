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
 * Round 67 — last active / presence: the packet codec. The
 * 7-byte frame round-trips, and anything that is not a presence
 * packet decodes to null — the handler falls through to the
 * handshake decode for those.
 */
class PresencePacketTest {

    @Test
    fun `a VIEWING packet round-trips`() {
        val bytes = PresencePacket.encode(viewing = true)
        assertThat(bytes.size).isEqualTo(PresencePacket.PRESENCE_SIZE)
        assertThat(PresencePacket.decode(bytes)).isTrue()
    }

    @Test
    fun `a STOP packet round-trips`() {
        val bytes = PresencePacket.encode(viewing = false)
        assertThat(PresencePacket.decode(bytes)).isFalse()
    }

    @Test
    fun `the type byte is 0x06`() {
        val bytes = PresencePacket.encode(viewing = true)
        assertThat(bytes[5]).isEqualTo(0x06.toByte())
    }

    @Test
    fun `a typing packet is not a presence packet`() {
        assertThat(PresencePacket.decode(E2eHandshake.encodeTyping(typing = true))).isNull()
    }

    @Test
    fun `a probe packet is not a presence packet`() {
        val keys = ByteArray(32) { 1 }
        assertThat(PresencePacket.decode(E2eHandshake.encodeProbe(keys, keys))).isNull()
    }

    @Test
    fun `the wrong length is not a presence packet`() {
        val bytes = PresencePacket.encode(viewing = true)
        assertThat(PresencePacket.decode(bytes.copyOf(6))).isNull()
        assertThat(PresencePacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `bad magic is not a presence packet`() {
        val bytes = PresencePacket.encode(viewing = true)
        bytes[0] = 0x00
        assertThat(PresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `a bad version is not a presence packet`() {
        val bytes = PresencePacket.encode(viewing = true)
        bytes[4] = 0x02
        assertThat(PresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `an unknown state byte reads as stopped, not as a failure`() {
        val bytes = PresencePacket.encode(viewing = true)
        bytes[6] = 0x02
        assertThat(PresencePacket.decode(bytes)).isFalse()
    }

    @Test
    fun `an empty byte array is not a presence packet`() {
        assertThat(PresencePacket.decode(ByteArray(0))).isNull()
    }
}
