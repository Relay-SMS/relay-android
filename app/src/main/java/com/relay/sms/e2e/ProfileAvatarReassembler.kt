/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 74 — the receive side of the chunked avatar transfer
 * (see [ProfileAvatarChunkPacket]): reassembles one peer's
 * thumbnail from its chunks, in memory, keyed by (sender,
 * profile timestamp).
 *
 * Chunks arrive in any order and duplicates are harmless —
 * the first copy of an index wins. A transfer completes when
 * every index 0..count-1 has arrived; the reassembled bytes
 * are then handed to the caller, which validates them (magic
 * bytes — see [ProfileAvatarCodec.isValidImageBytes]) and
 * stores them. A transfer that never completes is forgotten
 * when a chunk for a NEWER timestamp arrives for the same
 * sender (a newer profile supersedes the old transfer), when
 * a chunk for a different count arrives for the same
 * timestamp (a re-send with a different thumbnail size —
 * the old partial is stale), or after [STALE_TRANSFER_MS]
 * without a new chunk.
 *
 * Pure Kotlin, no Android APIs, no I/O — fully unit-testable
 * on the JVM. One instance serves all peers (the handler
 * holds it); the map is capped at [MAX_TRANSFERS] senders so
 * a peer that dribbles one chunk forever cannot grow it
 * without bound.
 */
class ProfileAvatarReassembler {

    /** One in-flight transfer: which profile it belongs to, the chunks seen so far, and when the last one arrived. */
    private data class Transfer(
        val updatedAtMs: Long,
        val chunkCount: Int,
        val chunks: MutableMap<Int, ByteArray> = mutableMapOf(),
        var lastChunkAtMs: Long = 0L,
    )

    private val transfers = mutableMapOf<String, Transfer>()

    /**
     * Records one chunk from [senderAddress] for the profile
     * written at [updatedAtMs]. Returns the reassembled
     * thumbnail bytes when this chunk completes the transfer,
     * or null when more chunks are still missing. [nowMs] is
     * the arrival time (the caller passes
     * `System.currentTimeMillis()`). Never throws.
     */
    // Chunks arrive on a multi-thread dispatcher: every
    // entry point is synchronized so concurrent chunks can
    // neither lose a transfer nor corrupt the map.
    @Synchronized
    fun addChunk(
        senderAddress: String,
        chunk: ProfileAvatarChunkPacket.Decoded,
        nowMs: Long,
    ): ByteArray? {
        val key = senderAddress
        val existing = transfers[key]
        val transfer = when {
            existing == null ->
                Transfer(chunk.updatedAtMs, chunk.chunkCount).also { transfers[key] = it }
            chunk.updatedAtMs < existing.updatedAtMs ->
                // An older profile's chunk, arriving late: the
                // transfer it belongs to is already superseded.
                return null
            chunk.updatedAtMs != existing.updatedAtMs || chunk.chunkCount != existing.chunkCount ->
                // A newer profile, or a re-send with a different
                // size: the old partial is stale — start fresh.
                Transfer(chunk.updatedAtMs, chunk.chunkCount).also { transfers[key] = it }
            else -> existing
        }
        transfer.lastChunkAtMs = nowMs
        // A re-sent chunk (same index, different bytes) is
        // the newer copy: keeping the first poisoned the
        // hash with no recovery.
        transfer.chunks[chunk.chunkIndex] = chunk.payload
        pruneStale(nowMs)
        if (transfer.chunks.size != transfer.chunkCount) return null
        transfers.remove(key)
        return assemble(transfer)
    }

    /** Joins a complete transfer's chunks in index order, or null when one is missing. */
    private fun assemble(transfer: Transfer): ByteArray? {
        val out = ByteArray(transfer.chunks.values.sumOf { it.size })
        var offset = 0
        for (index in 0 until transfer.chunkCount) {
            val bytes = transfer.chunks[index] ?: return null
            bytes.copyInto(out, offset)
            offset += bytes.size
        }
        return out
    }

    /** The profile timestamp of [senderAddress]'s in-flight transfer, or 0 when none. */
    @Synchronized
    fun inFlightTimestamp(senderAddress: String): Long =
        transfers[senderAddress]?.updatedAtMs ?: 0L

    /**
     * The missing chunk indices of [senderAddress]'s in-flight
     * transfer for the profile written at [updatedAtMs], with
     * the transfer's chunk count — or null when no such
     * transfer is in flight (none started, a different
     * profile's transfer, or already complete). The
     * missing-chunk repair request is built from this.
     */
    @Synchronized
    fun missingIndices(senderAddress: String, updatedAtMs: Long): Pair<Int, List<Int>>? {
        val transfer = transfers[senderAddress] ?: return null
        if (transfer.updatedAtMs != updatedAtMs) return null
        val missing = (0 until transfer.chunkCount)
            .filter { it !in transfer.chunks }
        return if (missing.isEmpty()) null else transfer.chunkCount to missing
    }

    companion object {
        /** A transfer with no new chunk for this long is forgotten. */
        const val STALE_TRANSFER_MS: Long = 10 * 60 * 1000L

        /** Most senders with an in-flight transfer at once. */
        const val MAX_TRANSFERS: Int = 20
    }

    private fun pruneStale(nowMs: Long) {
        val expired = transfers.entries
            .filter { nowMs - it.value.lastChunkAtMs > STALE_TRANSFER_MS }
            .map { it.key }
        for (key in expired) transfers.remove(key)
        if (transfers.size <= MAX_TRANSFERS) return
        // Evict the OLDEST over the cap. (This used to drop
        // the newest — including the transfer that just
        // arrived, which then could never complete.)
        val sorted = transfers.entries.sortedBy { it.value.lastChunkAtMs }
        for (entry in sorted.take(transfers.size - MAX_TRANSFERS)) {
            transfers.remove(entry.key)
        }
    }
}
