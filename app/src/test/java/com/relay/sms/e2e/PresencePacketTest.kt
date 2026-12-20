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
        assertThat(bytes.size).isEqualTo(PresencePacket.PRESENCE_V2_SIZE)
        assertThat(bytes.size).isEqualTo(31)
        assertThat(PresencePacket.decode(bytes)).isTrue()
        assertThat(PresencePacket.decodeSignal(bytes)?.state)
            .isEqualTo(PresenceState.ViewingBottom)
    }

    @Test
    fun `a v2 packet carries state read watermark and message id`() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        val bytes = PresencePacket.encode(
            PresenceSignal(PresenceState.ViewingScrolled, 1_800_000_000_000L, id),
        )
        assertThat(bytes[4]).isEqualTo(0x02.toByte())
        assertThat(bytes[6]).isEqualTo(0x02.toByte())
        val decoded = PresencePacket.decodeSignal(bytes)
        assertThat(decoded?.state).isEqualTo(PresenceState.ViewingScrolled)
        assertThat(decoded?.viewing).isTrue()
        assertThat(decoded?.readUpToMs).isEqualTo(1_800_000_000_000L)
        assertThat(decoded?.e2eMessageId).isEqualTo(id)
    }

    @Test
    fun `a v2 packet with no message id carries a zero uuid`() {
        val decoded = PresencePacket.decodeSignal(
            PresencePacket.encode(PresenceSignal(PresenceState.Away, 42L)),
        )
        assertThat(decoded?.state).isEqualTo(PresenceState.Away)
        assertThat(decoded?.readUpToMs).isEqualTo(42L)
        assertThat(decoded?.e2eMessageId).isNull()
    }

    @Test
    fun `a legacy v1 packet decodes as bottom or away with no claim`() {
        val viewing = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01, 0x06, 0x01)
        val decoded = PresencePacket.decodeSignal(viewing)
        assertThat(decoded?.state).isEqualTo(PresenceState.ViewingBottom)
        assertThat(decoded?.readUpToMs).isEqualTo(0L)
        assertThat(decoded?.e2eMessageId).isNull()
        val stopped = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01, 0x06, 0x00)
        assertThat(PresencePacket.decodeSignal(stopped)?.state)
            .isEqualTo(PresenceState.Away)
        assertThat(PresencePacket.decode(stopped)).isFalse()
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
        bytes[4] = 0x03
        assertThat(PresencePacket.decode(bytes)).isNull()
        // V2 size with the v1 version is not a packet either.
        bytes[4] = 0x01
        assertThat(PresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `an unknown v2 state byte reads as away, not as a failure`() {
        val bytes = PresencePacket.encode(viewing = true)
        bytes[6] = 0x09
        assertThat(PresencePacket.decode(bytes)).isFalse()
        assertThat(PresencePacket.decodeSignal(bytes)?.state)
            .isEqualTo(PresenceState.Away)
    }

    @Test
    fun `an empty byte array is not a presence packet`() {
        assertThat(PresencePacket.decode(ByteArray(0))).isNull()
    }
}
