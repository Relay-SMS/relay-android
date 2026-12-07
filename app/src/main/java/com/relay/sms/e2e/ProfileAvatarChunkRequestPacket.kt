/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer

/**
 * Avatar-propagation round 3 — missing-chunk repair for the
 * profile avatar thumbnail (see [ProfileAvatarChunkPacket]).
 * The receiver sends this when the sender's repeat profile
 * packet lands (the burst-end marker) but its reassembly is
 * still incomplete: exactly the missing chunk indices, as a
 * bitmap, so the sender re-sends only those instead of the
 * whole burst — and instead of the receiver waiting for a
 * thread-open refresh that re-bursts everything.
 *
 *     [RLYH:4][version:1][type:1=0x12][updated at:8][avatar hash:8][count:1][missing bitmap]
 *
 * The bitmap is ceil(count / 8) bytes, bit i (LSB-first within
 * each byte) set when chunk i is missing. At most
 * [ProfileAvatarChunkPacket.MAX_CHUNKS] chunks, so the frame
 * is at most 32 bytes — one data-SMS segment. An old build
 * drops the unknown `0x12` type silently; the receiver's
 * thread-open profile request remains the fallback repair
 * against such a peer. Data SMS only, never `RLYH:` text,
 * like every profile packet.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ProfileAvatarChunkRequestPacket {

    /** The chunk-request packet type byte. */
    const val TYPE_PROFILE_AVATAR_CHUNK_REQUEST: Byte = 0x12

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val AVATAR_HASH_OFFSET: Int = HEADER_SIZE + Long.SIZE_BYTES
    private const val COUNT_OFFSET: Int = AVATAR_HASH_OFFSET + ProfilePacket.AVATAR_HASH_BYTES
    private const val BITMAP_OFFSET: Int = COUNT_OFFSET + 1
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** One decoded repair request: which thumbnail, and which chunks are missing. */
    data class Decoded(
        /** The profile timestamp the thumbnail belongs to (epoch ms). */
        val updatedAtMs: Long,
        /** The thumbnail hash the receiver is assembling (16 lowercase hex chars). */
        val avatarHashHex: String,
        /** How many chunks the thumbnail has in total. */
        val chunkCount: Int,
        /** The missing chunk indices, ascending, each below [chunkCount]. */
        val missingIndices: List<Int>,
    )

    /**
     * Encode one repair request. [missingIndices] must be
     * non-empty, distinct, and below [chunkCount]; the hash
     * must be 16 lowercase hex chars. Anything else is a
     * caller bug, not a packet worth sending.
     */
    fun encode(
        updatedAtMs: Long,
        avatarHashHex: String,
        chunkCount: Int,
        missingIndices: List<Int>,
    ): ByteArray {
        require(chunkCount in 1..ProfileAvatarChunkPacket.MAX_CHUNKS) {
            "chunk count must be 1..${ProfileAvatarChunkPacket.MAX_CHUNKS}"
        }
        require(missingIndices.isNotEmpty()) { "missing indices must not be empty" }
        require(missingIndices.distinct().size == missingIndices.size) {
            "missing indices must be distinct"
        }
        require(missingIndices.all { it in 0 until chunkCount }) {
            "missing indices must be below the chunk count"
        }
        require(
            avatarHashHex.length == ProfilePacket.AVATAR_HASH_BYTES * 2 &&
                avatarHashHex.all { it in '0'..'9' || it in 'a'..'f' },
        ) { "avatar hash must be 16 lowercase hex chars" }
        val bitmap = ByteArray((chunkCount + 7) / 8)
        for (index in missingIndices) {
            bitmap[index / 8] = (bitmap[index / 8].toInt() or (1 shl (index % 8))).toByte()
        }
        return ByteArray(BITMAP_OFFSET + bitmap.size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PROFILE_AVATAR_CHUNK_REQUEST
            ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES).putLong(updatedAtMs)
            for (i in 0 until ProfilePacket.AVATAR_HASH_BYTES) {
                this[AVATAR_HASH_OFFSET + i] =
                    avatarHashHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            this[COUNT_OFFSET] = chunkCount.toByte()
            bitmap.copyInto(this, BITMAP_OFFSET)
        }
    }

    /**
     * Decode one repair request: our magic, version and type,
     * a count within 1..[ProfileAvatarChunkPacket.MAX_CHUNKS],
     * a bitmap of exactly ceil(count / 8) bytes, at least one
     * missing bit, and no bits set at or beyond the count.
     * Returns null for anything else. Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val count = bytes.getOrNull(COUNT_OFFSET)?.toInt()?.and(0xFF)
        val isRequest = count != null &&
            count in 1..ProfileAvatarChunkPacket.MAX_CHUNKS &&
            bytes.size == BITMAP_OFFSET + (count + 7) / 8 &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE_AVATAR_CHUNK_REQUEST
        if (!isRequest) return null
        val chunkCount = count
        val missing = (0 until chunkCount).filter { index ->
            bytes[BITMAP_OFFSET + index / 8].toInt() and (1 shl (index % 8)) != 0
        }
        val strayBits = (chunkCount until ((chunkCount + 7) / 8) * 8).any { index ->
            bytes[BITMAP_OFFSET + index / 8].toInt() and (1 shl (index % 8)) != 0
        }
        if (missing.isEmpty() || strayBits) return null
        val hashHex = bytes
            .copyOfRange(AVATAR_HASH_OFFSET, AVATAR_HASH_OFFSET + ProfilePacket.AVATAR_HASH_BYTES)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return Decoded(
            updatedAtMs = ByteBuffer.wrap(bytes, UPDATED_AT_OFFSET, Long.SIZE_BYTES).long,
            avatarHashHex = hashHex,
            chunkCount = chunkCount,
            missingIndices = missing,
        )
    }
}
