/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Reassembles plain-SMS avatar sub-chunk parts
 * ([ProfileAvatarSubChunkPacket]) back into whole chunks for
 * [ProfileAvatarReassembler]. Parts arrive in any order over
 * minutes (slow pacing); a completed chunk is returned once
 * and its entry dropped. Bounded: at most [MAX_ENTRIES]
 * in-flight chunks, entries stale after [STALE_MS] are pruned
 * on the next part — a repair that never completes cannot
 * accumulate state.
 */
internal class ProfileAvatarSubChunkReassembler {

    private class Entry(
        val chunkCount: Int,
        val partCount: Int,
        val parts: MutableMap<Int, ByteArray> = mutableMapOf(),
        var lastPartAtMs: Long = 0L,
    )

    private val entries = mutableMapOf<String, Entry>()

    /**
     * Records one part from [senderAddress]; returns the whole
     * chunk when this part completes it, else null. Never throws.
     */
    @Synchronized
    fun addPart(
        senderAddress: String,
        part: ProfileAvatarSubChunkPacket.Decoded,
        nowMs: Long,
    ): ProfileAvatarChunkPacket.Decoded? {
        pruneStale(nowMs)
        val key = "$senderAddress|${part.updatedAtMs}|${part.chunkIndex}"
        val existing = entries[key]
        val entry = when {
            existing == null -> Entry(part.chunkCount, part.partCount)
                .also { entries[key] = it }
            existing.chunkCount != part.chunkCount ||
                existing.partCount != part.partCount ->
                // A re-send with a different shape supersedes.
                Entry(part.chunkCount, part.partCount).also { entries[key] = it }
            else -> existing
        }
        entry.lastPartAtMs = nowMs
        entry.parts[part.partIndex] = part.payload
        if (entry.parts.size != entry.partCount) return null
        entries.remove(key)
        val payload = ByteArray(entry.parts.values.sumOf { it.size })
        var offset = 0
        for (index in 0 until entry.partCount) {
            val slice = entry.parts[index] ?: return null
            slice.copyInto(payload, offset)
            offset += slice.size
        }
        if (payload.size > ProfileAvatarChunkPacket.MAX_CHUNK_BYTES) return null
        return ProfileAvatarChunkPacket.Decoded(
            updatedAtMs = part.updatedAtMs,
            chunkIndex = part.chunkIndex,
            chunkCount = part.chunkCount,
            payload = payload,
        )
    }

    private fun pruneStale(nowMs: Long) {
        entries.entries.removeAll { nowMs - it.value.lastPartAtMs > STALE_MS }
        while (entries.size >= MAX_ENTRIES) {
            val oldest = entries.minByOrNull { it.value.lastPartAtMs } ?: break
            entries.remove(oldest.key)
        }
    }

    companion object {
        const val MAX_ENTRIES: Int = 64
        const val STALE_MS: Long = 15 * 60 * 1000L
    }
}
