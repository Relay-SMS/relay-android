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
 * Missing-chunk repair packet: round-trip, bitmap edges,
 * and malformed frames decode as null (never throw).
 */
class ProfileAvatarChunkRequestPacketTest {

    private val hash = "0123456789abcdef"

    @Test
    fun `round trips missing indices`() {
        val decoded = ProfileAvatarChunkRequestPacket.decode(
            ProfileAvatarChunkRequestPacket.encode(456L, hash, 26, listOf(0, 3, 25)),
        )
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.updatedAtMs).isEqualTo(456L)
        assertThat(decoded.avatarHashHex).isEqualTo(hash)
        assertThat(decoded.chunkCount).isEqualTo(26)
        assertThat(decoded.missingIndices).containsExactly(0, 3, 25).inOrder()
    }

    @Test
    fun `max chunk count fits one segment`() {
        val packet = ProfileAvatarChunkRequestPacket.encode(
            1L,
            hash,
            ProfileAvatarChunkPacket.MAX_CHUNKS,
            listOf(ProfileAvatarChunkPacket.MAX_CHUNKS - 1),
        )
        assertThat(packet.size).isAtMost(ProfileAvatarChunkPacket.MAX_WIRE_PACKET_BYTES)
        assertThat(ProfileAvatarChunkRequestPacket.decode(packet)?.missingIndices)
            .containsExactly(ProfileAvatarChunkPacket.MAX_CHUNKS - 1)
    }

    @Test
    fun `malformed frames decode as null`() {
        assertThat(ProfileAvatarChunkRequestPacket.decode(byteArrayOf())).isNull()
        val good = ProfileAvatarChunkRequestPacket.encode(1L, hash, 10, listOf(2))
        // No missing bits.
        val none = good.copyOf()
        none[none.lastIndex] = 0
        none[none.lastIndex - 1] = 0
        assertThat(ProfileAvatarChunkRequestPacket.decode(none)).isNull()
        // Stray bit beyond the count.
        val stray = good.copyOf()
        stray[stray.lastIndex] = (stray[stray.lastIndex].toInt() or 0x80).toByte()
        assertThat(ProfileAvatarChunkRequestPacket.decode(stray)).isNull()
        // Wrong type byte.
        val wrongType = good.copyOf()
        wrongType[5] = 0x10
        assertThat(ProfileAvatarChunkRequestPacket.decode(wrongType)).isNull()
    }

    @Test
    fun `encode rejects caller bugs`() {
        assertThrows<IllegalArgumentException> {
            ProfileAvatarChunkRequestPacket.encode(1L, hash, 10, emptyList())
        }
        assertThrows<IllegalArgumentException> {
            ProfileAvatarChunkRequestPacket.encode(1L, hash, 10, listOf(10))
        }
        assertThrows<IllegalArgumentException> {
            ProfileAvatarChunkRequestPacket.encode(1L, "xyz", 10, listOf(1))
        }
    }
}
