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
 * Round 74 — profile sync (wire format): the `0x10` avatar
 * chunk packets split a thumbnail into ≤ 117-byte payloads,
 * each chunk round-trips, and garbage never decodes.
 */
class ProfileAvatarChunkPacketTest {

    private val thumbnail = ByteArray(300) { (it % 251).toByte() }

    @Test
    fun `a thumbnail splits into 117-byte payloads`() {
        val chunks = ProfileAvatarChunkPacket.chunk(thumbnail)

        assertThat(chunks).hasSize(3)
        assertThat(chunks[0].size).isEqualTo(117)
        assertThat(chunks[1].size).isEqualTo(117)
        assertThat(chunks[2].size).isEqualTo(66)
        assertThat(chunks.flatMap { it.asList() }.toByteArray())
            .isEqualTo(thumbnail)
    }

    @Test
    fun `a thumbnail under one chunk stays whole`() {
        val small = ByteArray(96) { it.toByte() }
        val chunks = ProfileAvatarChunkPacket.chunk(small)
        assertThat(chunks).hasSize(1)
        // Content equality: chunk() copies the bytes, so the
        // single chunk is a different ByteArray instance holding
        // the same bytes — containsExactly would compare by
        // reference and fail.
        assertThat(chunks[0]).isEqualTo(small)
    }

    @Test
    fun `each chunk round-trips its index count and payload`() {
        val chunks = ProfileAvatarChunkPacket.chunk(thumbnail)
        val updatedAt = 1_700_000_000_000L
        chunks.forEachIndexed { index, payload ->
            val decoded = ProfileAvatarChunkPacket.decode(
                ProfileAvatarChunkPacket.encode(updatedAt, index, chunks.size, payload),
            )
            assertThat(decoded).isEqualTo(
                ProfileAvatarChunkPacket.Decoded(
                    updatedAtMs = updatedAt,
                    chunkIndex = index,
                    chunkCount = chunks.size,
                    payload = payload,
                ),
            )
        }
    }

    @Test
    fun `a chunk packet fits one data-SMS segment`() {
        val packet = ProfileAvatarChunkPacket.encode(
            1L,
            0,
            1,
            ByteArray(ProfileAvatarChunkPacket.MAX_CHUNK_BYTES) { 7 },
        )
        assertThat(packet.size).isAtMost(ProfileAvatarChunkPacket.MAX_WIRE_PACKET_BYTES)
    }

    @Test
    fun `a max-size thumbnail fits the chunk cap`() {
        // Regression: MAX_THUMBNAIL_BYTES (8 KB) exceeded
        // MAX_CHUNKS * MAX_CHUNK_BYTES (40 * 117 = 4680), so
        // chunk() threw and the sender silently sent nothing.
        val max = ByteArray(ProfileAvatarCodec.MAX_THUMBNAIL_BYTES) { (it % 251).toByte() }
        val chunks = ProfileAvatarChunkPacket.chunk(max)
        assertThat(chunks.size).isAtMost(ProfileAvatarChunkPacket.MAX_CHUNKS)
        assertThat(chunks.flatMap { it.asList() }.toByteArray()).isEqualTo(max)
    }

    @Test
    fun `an empty thumbnail is a caller bug`() {
        val error = runCatching {
            ProfileAvatarChunkPacket.chunk(ByteArray(0))
        }.exceptionOrNull()
        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `garbage never throws and never decodes`() {
        assertThat(ProfileAvatarChunkPacket.decode(byteArrayOf())).isNull()
        // A profile packet is not a chunk packet.
        val profile = ProfilePacket.encode(displayName = "K", updatedAtMs = 1L, avatarHashHex = null)
        assertThat(ProfileAvatarChunkPacket.decode(profile)).isNull()
        // An index at or past the count is not a chunk (index
        // lives at offset 14, count at 15).
        val bad = ProfileAvatarChunkPacket.encode(1L, 0, 1, byteArrayOf(1))
        bad[14] = 1 // chunkIndex = 1, chunkCount = 1
        assertThat(ProfileAvatarChunkPacket.decode(bad)).isNull()
    }
}
