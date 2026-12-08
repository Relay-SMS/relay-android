/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer

/**
 * Round 74 — profile avatar thumbnails (Relay-to-Relay, data
 * SMS): the chunked companion of the [ProfilePacket] (type
 * `0x0F`). One frame per chunk on the handshake port: the
 * 6-byte `RLYH` header with a new type byte (`0x10`), an
 * 8-byte big-endian epoch-millis timestamp (the SAME
 * timestamp as the profile packet this thumbnail belongs to
 * — the receiver keys reassembly on (sender, timestamp), so
 * a thumbnail from an older profile never overwrites a newer
 * one), one chunk-index byte, one chunk-count byte, and up
 * to [MAX_CHUNK_BYTES] bytes of the thumbnail (a 96 px JPEG,
 * see [ProfileAvatarCodec]):
 *
 *     [RLYH:4][version:1][type:1=0x10][updated at:8][index:1][count:1][thumbnail bytes]
 *
 * Type `0x10` is the next free type after the profile packet
 * (`0x0F`). A thumbnail is at most
 * [ProfileAvatarCodec.MAX_THUMBNAIL_BYTES] bytes, so a
 * transfer is at most [MAX_CHUNKS] chunks of
 * [MAX_CHUNK_BYTES] bytes each — at most 71 data-SMS
 * segments, one per chunk, sent once per profile change (or
 * explicit profile request) to each ENCRYPTED peer. Chunks arrive
 * in any order (and a duplicate chunk is harmless — the
 * reassembler keeps the first copy); the transfer completes
 * when every index 0..count-1 has arrived, and only then is
 * the reassembled thumbnail validated (magic bytes) and
 * stored. A transfer that never completes is forgotten when
 * a newer profile packet arrives (a different timestamp
 * starts a fresh reassembly) or after
 * [ProfileAvatarReassembler.STALE_TRANSFER_MS].
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * the profile packet. An old build drops the unknown `0x10`
 * type silently on the data-SMS path.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ProfileAvatarChunkPacket {

    /** The profile-avatar-chunk packet type byte. */
    const val TYPE_PROFILE_AVATAR_CHUNK: Byte = 0x10

    /**
     * Largest chunk packet [decode] accepts. Kept at the old
     * 140 so a packet from an older build still decodes if a
     * carrier ever delivers one.
     */
    const val MAX_PACKET_BYTES: Int = 140

    /**
     * Largest chunk packet [encode] may produce: one
     * port-addressed data-SMS segment carries at most 133
     * bytes of user data — the 140-byte SMS payload minus
     * the 7-byte application-port UDH. The old 140-byte
     * packets exceeded that, so full chunks never arrived
     * and no avatar transfer could complete (the name
     * packet, being small, worked — which is why names
     * synced and photos did not).
     */
    const val MAX_WIRE_PACKET_BYTES: Int = 133

    /** Largest thumbnail payload per chunk (133 - 16 header). */
    const val MAX_CHUNK_BYTES: Int = 117

    /** Smallest chunk packet: header + one payload byte. */
    const val MIN_PACKET_BYTES: Int = 17

    /** Most chunks one thumbnail may take (see [ProfileAvatarCodec.MAX_THUMBNAIL_BYTES]). */
    const val MAX_CHUNKS: Int = 71

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val INDEX_OFFSET: Int = HEADER_SIZE + Long.SIZE_BYTES
    private const val COUNT_OFFSET: Int = INDEX_OFFSET + 1
    private const val PAYLOAD_OFFSET: Int = COUNT_OFFSET + 1
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** One decoded avatar chunk: which profile it belongs to, its place, and its bytes. */
    data class Decoded(
        /** The profile timestamp this thumbnail belongs to (epoch ms). */
        val updatedAtMs: Long,
        /** This chunk's index (0-based). */
        val chunkIndex: Int,
        /** How many chunks the thumbnail has in total. */
        val chunkCount: Int,
        /** This chunk's thumbnail bytes (a copy — never the input array). */
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Decoded) return false
            return updatedAtMs == other.updatedAtMs &&
                chunkIndex == other.chunkIndex &&
                chunkCount == other.chunkCount &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = updatedAtMs.hashCode()
            result = 31 * result + chunkIndex
            result = 31 * result + chunkCount
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    /**
     * Encode one chunk: the header, the profile timestamp,
     * the index and count, and [payload] (1..[MAX_CHUNK_BYTES]
     * bytes). [chunkIndex] must be below [chunkCount], and
     * [chunkCount] must be within 1..[MAX_CHUNKS]; anything
     * else is a caller bug, not a packet worth sending.
     */
    fun encode(updatedAtMs: Long, chunkIndex: Int, chunkCount: Int, payload: ByteArray): ByteArray {
        require(chunkCount in 1..MAX_CHUNKS) { "chunk count must be 1..$MAX_CHUNKS" }
        require(chunkIndex in 0 until chunkCount) { "chunk index must be below the chunk count" }
        require(payload.size in 1..MAX_CHUNK_BYTES) { "chunk payload must be 1..$MAX_CHUNK_BYTES bytes" }
        return ByteArray(PAYLOAD_OFFSET + payload.size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PROFILE_AVATAR_CHUNK
            ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES).putLong(updatedAtMs)
            this[INDEX_OFFSET] = chunkIndex.toByte()
            this[COUNT_OFFSET] = chunkCount.toByte()
            payload.copyInto(this, PAYLOAD_OFFSET)
        }
    }

    /** Split [thumbnail] into chunk payloads (each at most [MAX_CHUNK_BYTES] bytes). Pure. */
    fun chunk(thumbnail: ByteArray): List<ByteArray> {
        require(thumbnail.isNotEmpty()) { "thumbnail must not be empty" }
        require(thumbnail.size <= MAX_CHUNKS * MAX_CHUNK_BYTES) {
            "thumbnail must fit in $MAX_CHUNKS chunks"
        }
        return thumbnail.asList().chunked(MAX_CHUNK_BYTES).map { it.toByteArray() }
    }

    /**
     * Decode one chunk packet: our magic, version and type, a
     * size within [MIN_PACKET_BYTES]..[MAX_PACKET_BYTES], an
     * index below the count, and a count within 1..[MAX_CHUNKS].
     * Returns the chunk, or null when these bytes are not a
     * chunk packet. Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val chunkIndex = bytes.getOrNull(INDEX_OFFSET)?.toInt()?.and(0xFF)
        val chunkCount = bytes.getOrNull(COUNT_OFFSET)?.toInt()?.and(0xFF)
        val isChunk = bytes.size in MIN_PACKET_BYTES..MAX_PACKET_BYTES &&
            chunkIndex != null && chunkCount != null &&
            chunkCount in 1..MAX_CHUNKS && chunkIndex < chunkCount &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE_AVATAR_CHUNK
        return if (isChunk) {
            Decoded(
                updatedAtMs = ByteBuffer.wrap(bytes, UPDATED_AT_OFFSET, Long.SIZE_BYTES).long,
                chunkIndex = chunkIndex!!,
                chunkCount = chunkCount!!,
                payload = bytes.copyOfRange(PAYLOAD_OFFSET, bytes.size),
            )
        } else {
            null
        }
    }
}
