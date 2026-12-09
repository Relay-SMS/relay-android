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
 * Plain-SMS avatar repair parts: probe-sized packets that old
 * builds swallow, reassembling into the exact missing chunk.
 */
class ProfileAvatarSubChunkPacketTest {

    @Test
    fun `parts are probe sized and reassemble the chunk out of order`() {
        val payload = ByteArray(117) { it.toByte() }
        val parts = ProfileAvatarSubChunkPacket.encodeParts(456L, 3, 20, payload)

        assertThat(parts).hasSize(3)
        assertThat(parts.all { it.size == E2eHandshake.PROBE_SIZE }).isTrue()
        // One hidden single-segment RLYH: text each.
        val texts = parts.map { E2eHandshakeSms.encode(it) }
        assertThat(texts.all { it.length == E2eHandshakeSms.PROBE_TEXT_LENGTH }).isTrue()
        assertThat(texts.all { E2eHandshakeSms.isHandshakeSms(it) }).isTrue()

        val reassembler = ProfileAvatarSubChunkReassembler()
        var chunk: ProfileAvatarChunkPacket.Decoded? = null
        for (text in texts.reversed()) {
            val part = ProfileAvatarSubChunkPacket.decode(
                E2eHandshakeSms.parse(text)!!,
            )!!
            chunk = reassembler.addPart("peer", part, 1_000L) ?: chunk
        }
        assertThat(chunk?.chunkIndex).isEqualTo(3)
        assertThat(chunk?.chunkCount).isEqualTo(20)
        assertThat(chunk?.payload).isEqualTo(payload)
    }

    @Test
    fun `short chunk is one part and incomplete parts yield nothing`() {
        val parts = ProfileAvatarSubChunkPacket.encodeParts(
            456L,
            0,
            1,
            byteArrayOf(1, 2, 3),
        )
        assertThat(parts).hasSize(1)
        val reassembler = ProfileAvatarSubChunkReassembler()
        val part = ProfileAvatarSubChunkPacket.decode(parts.single())!!
        val chunk = reassembler.addPart("peer", part, 1_000L)
        assertThat(chunk?.payload).isEqualTo(byteArrayOf(1, 2, 3))

        val big = ProfileAvatarSubChunkPacket.encodeParts(
            456L,
            1,
            20,
            ByteArray(117) { it.toByte() },
        )
        val first = ProfileAvatarSubChunkPacket.decode(big.first())!!
        assertThat(reassembler.addPart("peer", first, 2_000L)).isNull()
    }

    @Test
    fun `decode rejects wrong size type and short early part`() {
        val parts = ProfileAvatarSubChunkPacket.encodeParts(
            456L,
            3,
            20,
            ByteArray(117) { it.toByte() },
        )
        assertThat(ProfileAvatarSubChunkPacket.decode(parts.first().copyOf(69))).isNull()
        val wrongType = parts.first().copyOf().also { it[5] = 0x10 }
        assertThat(ProfileAvatarSubChunkPacket.decode(wrongType)).isNull()
        val shortEarly = parts.first().copyOf().also { it[18] = 10 }
        assertThat(ProfileAvatarSubChunkPacket.decode(shortEarly)).isNull()
    }
}
