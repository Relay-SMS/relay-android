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
 * Round 74 — profile sync: the avatar reassembler joins
 * out-of-order chunks, drops duplicates and stale transfers,
 * and never throws.
 */
class ProfileAvatarReassemblerTest {

    private val sender = "+33612345678"
    private val updatedAt = 1_700_000_000_000L
    private val thumbnail = ByteArray(300) { (it % 251).toByte() }

    private fun chunks(updatedAtMs: Long = updatedAt): List<ProfileAvatarChunkPacket.Decoded> {
        val parts = ProfileAvatarChunkPacket.chunk(thumbnail)
        return parts.mapIndexed { index, payload ->
            ProfileAvatarChunkPacket.Decoded(
                updatedAtMs = updatedAtMs,
                chunkIndex = index,
                chunkCount = parts.size,
                payload = payload,
            )
        }
    }

    @Test
    fun `in-order chunks reassemble on the last one`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()

        assertThat(reassembler.addChunk(sender, parts[0], 1000L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[1], 1001L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[2], 1002L)).isEqualTo(thumbnail)
    }

    @Test
    fun `missing indices names the dropped chunks`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()
        reassembler.addChunk(sender, parts[0], 1000L)
        val missing = reassembler.missingIndices(sender, updatedAt)
        assertThat(missing).isNotNull()
        assertThat(missing!!.first).isEqualTo(parts.size)
        assertThat(missing.second).containsExactly(1, 2).inOrder()
        // Wrong profile stamp / unknown sender: no transfer.
        assertThat(reassembler.missingIndices(sender, updatedAt + 1)).isNull()
        assertThat(reassembler.missingIndices("nobody", updatedAt)).isNull()
    }

    @Test
    fun `out-of-order chunks reassemble the same bytes`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()

        assertThat(reassembler.addChunk(sender, parts[2], 1000L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[0], 1001L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[1], 1002L)).isEqualTo(thumbnail)
    }

    @Test
    fun `a duplicate chunk does not complete the transfer early or corrupt it`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()

        assertThat(reassembler.addChunk(sender, parts[0], 1000L)).isNull()
        // The same chunk again: still missing 1 and 2.
        assertThat(reassembler.addChunk(sender, parts[0], 1001L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[1], 1002L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[2], 1003L)).isEqualTo(thumbnail)
    }

    @Test
    fun `a newer profile supersedes a partial transfer`() {
        val reassembler = ProfileAvatarReassembler()
        val old = chunks(updatedAtMs = updatedAt)
        val newer = chunks(updatedAtMs = updatedAt + 1)

        assertThat(reassembler.addChunk(sender, old[0], 1000L)).isNull()
        // The new profile's first chunk restarts the transfer:
        // the old partial is gone, so the old chunk 1 no longer
        // counts toward anything.
        assertThat(reassembler.addChunk(sender, newer[0], 1001L)).isNull()
        assertThat(reassembler.addChunk(sender, old[1], 1002L)).isNull()
        assertThat(reassembler.addChunk(sender, newer[1], 1003L)).isNull()
        assertThat(reassembler.addChunk(sender, newer[2], 1004L)).isEqualTo(thumbnail)
    }

    @Test
    fun `an older late chunk is dropped`() {
        val reassembler = ProfileAvatarReassembler()
        val old = chunks(updatedAtMs = updatedAt)
        val newer = chunks(updatedAtMs = updatedAt + 1)

        assertThat(reassembler.addChunk(sender, newer[0], 1000L)).isNull()
        assertThat(reassembler.addChunk(sender, old[0], 1001L)).isNull()
        assertThat(reassembler.inFlightTimestamp(sender)).isEqualTo(updatedAt + 1)
    }

    @Test
    fun `two senders reassemble independently`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()

        assertThat(reassembler.addChunk(sender, parts[0], 1000L)).isNull()
        assertThat(reassembler.addChunk("+33687654321", parts[0], 1001L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[1], 1002L)).isNull()
        assertThat(reassembler.addChunk("+33687654321", parts[1], 1003L)).isNull()
        assertThat(reassembler.addChunk(sender, parts[2], 1004L)).isEqualTo(thumbnail)
        assertThat(reassembler.addChunk("+33687654321", parts[2], 1005L)).isEqualTo(thumbnail)
    }

    @Test
    fun `a stale transfer is pruned when another sender's chunk arrives`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()

        assertThat(reassembler.addChunk(sender, parts[0], 1000L)).isNull()
        // 11 minutes later — past the 10-minute staleness — a
        // chunk from ANOTHER sender prunes the stale partial
        // first (a chunk from the same sender refreshes its own
        // transfer before pruning runs, so it never prunes
        // itself).
        val stale = ProfileAvatarReassembler.STALE_TRANSFER_MS + 60_000L
        assertThat(
            reassembler.addChunk("+33687654321", parts[0], 1000L + stale),
        ).isNull()
        assertThat(reassembler.inFlightTimestamp(sender)).isEqualTo(0L)
        // The sender's re-send now starts fresh.
        assertThat(reassembler.addChunk(sender, parts[0], 1000L + stale + 1)).isNull()
        assertThat(reassembler.addChunk(sender, parts[1], 1000L + stale + 2)).isNull()
        assertThat(reassembler.addChunk(sender, parts[2], 1000L + stale + 3))
            .isEqualTo(thumbnail)
    }

    @Test
    fun `over the transfer cap the oldest is evicted, not the newest`() {
        val reassembler = ProfileAvatarReassembler()
        val parts = chunks()
        // Fill past MAX_TRANSFERS with partial transfers.
        for (i in 0..ProfileAvatarReassembler.MAX_TRANSFERS) {
            reassembler.addChunk("sender$i", parts[0], 1000L + i)
        }
        // The newest sender's transfer survived: it completes.
        val newest = "sender${ProfileAvatarReassembler.MAX_TRANSFERS}"
        assertThat(reassembler.addChunk(newest, parts[1], 2000L)).isNull()
        assertThat(reassembler.addChunk(newest, parts[2], 2001L))
            .isEqualTo(thumbnail)
        // The oldest was evicted.
        assertThat(reassembler.inFlightTimestamp("sender0")).isEqualTo(0L)
    }

    @Test
    fun `concurrent chunks from many threads reassemble intact`() {
        val reassembler = ProfileAvatarReassembler()
        val big = ByteArray(124 * 20) { (it % 251).toByte() }
        val payloads = ProfileAvatarChunkPacket.chunk(big)
        val decoded = payloads.mapIndexed { index, payload ->
            ProfileAvatarChunkPacket.Decoded(updatedAt, index, payloads.size, payload)
        }
        val results = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val threads = decoded.map { chunk ->
            Thread {
                reassembler.addChunk(sender, chunk, 1000L)?.let { results.add(it) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertThat(results).hasSize(1)
        assertThat(results[0]).isEqualTo(big)
    }
}
