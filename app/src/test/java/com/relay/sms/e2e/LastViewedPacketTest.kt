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
 * Round 73 — last active / presence (boot-ping fix): the
 * packet codec. The 15-byte frame round-trips the reported
 * last-viewed time, and anything that is not a last-viewed
 * packet decodes to null — the handler falls through to the
 * next decode for those.
 */
class LastViewedPacketTest {

    private val viewedAtMs = 1_700_000_000_000L

    @Test
    fun `encode then decode round-trips the reported time`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        assertThat(bytes.size).isEqualTo(LastViewedPacket.LAST_VIEWED_SIZE)
        assertThat(LastViewedPacket.decode(bytes)).isEqualTo(viewedAtMs)
    }

    @Test
    fun `the type byte is 0x0D`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        assertThat(bytes[5]).isEqualTo(0x0D.toByte())
    }

    @Test
    fun `a presence packet is not a last-viewed packet`() {
        assertThat(LastViewedPacket.decode(PresencePacket.encode(viewing = true))).isNull()
    }

    @Test
    fun `a probe packet is not a last-viewed packet`() {
        val keys = ByteArray(32) { 1 }
        assertThat(LastViewedPacket.decode(E2eHandshake.encodeProbe(keys, keys))).isNull()
    }

    @Test
    fun `the wrong length is not a last-viewed packet`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        assertThat(LastViewedPacket.decode(bytes.copyOf(14))).isNull()
        assertThat(LastViewedPacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `bad magic is not a last-viewed packet`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        bytes[0] = 0x00
        assertThat(LastViewedPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a bad version is not a last-viewed packet`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        bytes[4] = 0x02
        assertThat(LastViewedPacket.decode(bytes)).isNull()
    }

    @Test
    fun `the timestamp is big-endian epoch millis`() {
        // 0x0000018B_CFE56800 = 1_700_000_000_000 — the first
        // timestamp byte is the most significant one.
        val bytes = LastViewedPacket.encode(viewedAtMs)
        assertThat(bytes.slice(6..13).map { it.toInt() and 0xFF }).containsExactly(
            0x00,
            0x00,
            0x01,
            0x8B,
            0xCF,
            0xE5,
            0x68,
            0x00,
        ).inOrder()
    }

    @Test
    fun `an empty byte array is not a last-viewed packet`() {
        assertThat(LastViewedPacket.decode(ByteArray(0))).isNull()
    }
}
