/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer

/**
 * Avatar repair over plain SMS (Kristin's combo, 2026-12-08):
 * the initial avatar burst and the profile packet travel by
 * data SMS as before, but the MISSING chunks a receiver asks
 * for are re-sent as regular `RLYH:` text SMS — carriers were
 * dropping a quarter of the port-addressed data-SMS chunks,
 * while plain SMS gets through. Still SMS only: no internet,
 * no MMS, no data plan needed for avatars.
 *
 * One missing chunk (up to 117 payload bytes) does not fit a
 * single GSM-7 segment base64'd, so it is split into parts of
 * [MAX_PART_BYTES] and each part rides a packet of EXACTLY
 * [PACKET_BYTES] bytes — the probe size. That size is the
 * hiding mechanism: an old build's handshake-SMS gate accepts
 * a 70-byte `RLYH:` body, its handshake decoder drops the
 * unknown `0x14` type silently, and nothing ever shows as a
 * bubble (the capability-declaration precedent). A new build
 * decodes the type in [E2eHandshakeHandler.handleSms] before
 * the handshake decode and reassembles the chunk.
 *
 *     [RLYH:4][version:1][type:1=0x14][updated at:8]
 *     [chunk index:1][chunk count:1][part index:1]
 *     [part count:1][payload length:1][payload][zero pad]
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ProfileAvatarSubChunkPacket {

    /** The avatar sub-chunk packet type byte. */
    const val TYPE_PROFILE_AVATAR_SUB_CHUNK: Byte = 0x14

    /** Exact packet size: the probe size old builds swallow. */
    const val PACKET_BYTES: Int = 70

    /** Largest payload slice per part (70 - 19 header). */
    const val MAX_PART_BYTES: Int = 51

    /** Most parts one chunk may take (117 payload bytes / 51). */
    const val MAX_PARTS: Int = 3

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val INDEX_OFFSET: Int = UPDATED_AT_OFFSET + Long.SIZE_BYTES
    private const val COUNT_OFFSET: Int = INDEX_OFFSET + 1
    private const val PART_INDEX_OFFSET: Int = COUNT_OFFSET + 1
    private const val PART_COUNT_OFFSET: Int = PART_INDEX_OFFSET + 1
    private const val PAYLOAD_LENGTH_OFFSET: Int = PART_COUNT_OFFSET + 1
    private const val PAYLOAD_OFFSET: Int = PAYLOAD_LENGTH_OFFSET + 1
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** One decoded sub-chunk part. */
    data class Decoded(
        val updatedAtMs: Long,
        val chunkIndex: Int,
        val chunkCount: Int,
        val partIndex: Int,
        val partCount: Int,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Decoded) return false
            return updatedAtMs == other.updatedAtMs &&
                chunkIndex == other.chunkIndex &&
                chunkCount == other.chunkCount &&
                partIndex == other.partIndex &&
                partCount == other.partCount &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = updatedAtMs.hashCode()
            result = 31 * result + chunkIndex
            result = 31 * result + chunkCount
            result = 31 * result + partIndex
            result = 31 * result + partCount
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    /**
     * Split one missing chunk's [payload] into its plain-SMS
     * part packets, each exactly [PACKET_BYTES] bytes.
     */
    fun encodeParts(
        updatedAtMs: Long,
        chunkIndex: Int,
        chunkCount: Int,
        payload: ByteArray,
    ): List<ByteArray> {
        require(chunkCount in 1..ProfileAvatarChunkPacket.MAX_CHUNKS) {
            "chunk count must be 1..${ProfileAvatarChunkPacket.MAX_CHUNKS}"
        }
        require(chunkIndex in 0 until chunkCount) { "chunk index must be below the chunk count" }
        require(payload.size in 1..ProfileAvatarChunkPacket.MAX_CHUNK_BYTES) {
            "chunk payload must be 1..${ProfileAvatarChunkPacket.MAX_CHUNK_BYTES} bytes"
        }
        val slices = payload.asList().chunked(MAX_PART_BYTES).map { it.toByteArray() }
        return slices.mapIndexed { partIndex, slice ->
            ByteArray(PACKET_BYTES).apply {
                MAGIC.copyInto(this, 0)
                this[4] = VERSION
                this[5] = TYPE_PROFILE_AVATAR_SUB_CHUNK
                ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES).putLong(updatedAtMs)
                this[INDEX_OFFSET] = chunkIndex.toByte()
                this[COUNT_OFFSET] = chunkCount.toByte()
                this[PART_INDEX_OFFSET] = partIndex.toByte()
                this[PART_COUNT_OFFSET] = slices.size.toByte()
                this[PAYLOAD_LENGTH_OFFSET] = slice.size.toByte()
                slice.copyInto(this, PAYLOAD_OFFSET)
            }
        }
    }

    /** Decode one part packet, or null when these bytes are not one. Never throws. */
    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size != PACKET_BYTES) return null
        val chunkIndex = bytes[INDEX_OFFSET].toInt() and 0xFF
        val chunkCount = bytes[COUNT_OFFSET].toInt() and 0xFF
        val partIndex = bytes[PART_INDEX_OFFSET].toInt() and 0xFF
        val partCount = bytes[PART_COUNT_OFFSET].toInt() and 0xFF
        val payloadLength = bytes[PAYLOAD_LENGTH_OFFSET].toInt() and 0xFF
        val valid = bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE_AVATAR_SUB_CHUNK &&
            chunkCount in 1..ProfileAvatarChunkPacket.MAX_CHUNKS &&
            chunkIndex < chunkCount &&
            partCount in 1..MAX_PARTS &&
            partIndex < partCount &&
            payloadLength in 1..MAX_PART_BYTES &&
            // Only the last part may be short; a short earlier
            // part would silently shift the chunk's bytes.
            (partIndex == partCount - 1 || payloadLength == MAX_PART_BYTES)
        if (!valid) return null
        return Decoded(
            updatedAtMs = ByteBuffer.wrap(bytes, UPDATED_AT_OFFSET, Long.SIZE_BYTES).long,
            chunkIndex = chunkIndex,
            chunkCount = chunkCount,
            partIndex = partIndex,
            partCount = partCount,
            payload = bytes.copyOfRange(PAYLOAD_OFFSET, PAYLOAD_OFFSET + payloadLength),
        )
    }
}
