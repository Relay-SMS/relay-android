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
 * Round 73 — group presence (boot-ping fix, wire format): a
 * 31-byte frame — header, 16-byte group id, 8-byte timestamp —
 * that decodes back to the same group and reported time, and
 * never collides with the 15-byte 1:1 last-viewed packet or the
 * 23-byte group presence packet: the types are disjoint, so a
 * 1:1 peer parses old frames exactly as before and a group
 * frame is never mistaken for one.
 */
class GroupLastViewedPacketTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"
    private val viewedAtMs = 1_700_000_000_000L

    @Test
    fun `encode then decode round-trips the group id and reported time`() {
        val bytes = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        assertThat(bytes.size).isEqualTo(GroupLastViewedPacket.GROUP_LAST_VIEWED_SIZE)
        val decoded = GroupLastViewedPacket.decode(bytes)
        assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
        assertThat(decoded?.viewedAtMs).isEqualTo(viewedAtMs)
    }

    @Test
    fun `the frame is 31 bytes with the group type byte`() {
        val bytes = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        assertThat(bytes.size).isEqualTo(31)
        assertThat(bytes[5]).isEqualTo(GroupLastViewedPacket.TYPE_GROUP_LAST_VIEWED)
        assertThat(bytes[5]).isEqualTo(0x0E.toByte())
    }

    @Test
    fun `a 1-1 last-viewed packet is not a group last-viewed packet`() {
        val bytes = LastViewedPacket.encode(viewedAtMs)
        assertThat(GroupLastViewedPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group last-viewed packet is not a 1-1 last-viewed packet`() {
        val bytes = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        assertThat(LastViewedPacket.decode(bytes)).isNull()
    }

    @Test
    fun `a group last-viewed packet is not a group presence packet`() {
        val bytes = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        assertThat(GroupPresencePacket.decode(bytes)).isNull()
        assertThat(PresencePacket.decode(bytes)).isNull()
    }

    @Test
    fun `a truncated or extended frame does not decode`() {
        val bytes = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        assertThat(GroupLastViewedPacket.decode(bytes.copyOf(30))).isNull()
        assertThat(GroupLastViewedPacket.decode(bytes + 0x00.toByte())).isNull()
    }

    @Test
    fun `bad magic or version does not decode`() {
        val badMagic = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        badMagic[0] = 0x00
        assertThat(GroupLastViewedPacket.decode(badMagic)).isNull()
        val badVersion = GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        badVersion[4] = 0x02
        assertThat(GroupLastViewedPacket.decode(badVersion)).isNull()
    }

    @Test
    fun `an invalid group id is rejected at encode time`() {
        assertThrows<IllegalArgumentException> {
            GroupLastViewedPacket.encode("not-hex", viewedAtMs)
        }
    }

    @Test
    fun `an empty byte array is not a group last-viewed packet`() {
        assertThat(GroupLastViewedPacket.decode(ByteArray(0))).isNull()
    }
}
