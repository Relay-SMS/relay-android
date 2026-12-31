/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.nio.ByteBuffer

/**
 * One encrypted media dispatch over the direct channel
 * (Kristin, 2026-12-30): the same ciphertext parts the MMS
 * path carries (`relay-media-<id>.bin`), streamed over the
 * ordered DTLS data channel, with the media-key payloads
 * that would otherwise ride an SMS in the BEGIN header.
 * One op is one MMS unit — a whole photo/video/sticker/
 * GIF/voice message, or ONE HD chunk — so the final ack is
 * the per-chunk ack: chunks acked direct are never re-sent,
 * and only an un-acked chunk falls back to MMS.
 *
 * Flow: BEGIN (part names/sizes + key payloads) → BEGIN ack
 * (accept / already-have / refuse) → DATA packets in order
 * → final ack after the receiver's durable insert (or a
 * dedupe hit on the part names). CANCEL discards a partial
 * reassembly. The channel's DTLS session, whose fingerprint
 * arrived inside the Olm-encrypted signal, is the
 * authentication, exactly as for [DirectTextCodec]; the
 * parts stay AES-GCM ciphertext under their per-file keys
 * regardless, so the channel never carries plaintext media.
 *
 * Type bytes 0x19-0x1C follow keepalive 0x17/0x18. An older
 * direct build drops the unknown types in its packet gate
 * and never acks; the sender is capability-gated (flags3
 * bit 2) so it never sends these to such a peer, and the
 * ack timeout + one MMS fallback is the backstop.
 */
object DirectMediaCodec {

    const val TYPE_BEGIN: Byte = 0x19
    const val TYPE_DATA: Byte = 0x1A
    const val TYPE_ACK: Byte = 0x1B
    const val TYPE_CANCEL: Byte = 0x1C

    /** Parts in one op (a multi-photo MMS stays well under). */
    const val MAX_PARTS: Int = 16

    /** One ciphertext part's cap (MMS units are ≤ ~300 KiB). */
    const val MAX_PART_BYTES: Int = 1024 * 1024

    /** Whole-op ciphertext cap across parts. */
    const val MAX_TOTAL_BYTES: Int = 2 * 1024 * 1024

    /** One key payload's cap (caption-carrying keys included). */
    const val MAX_KEY_PAYLOAD_BYTES: Int = 8192

    /** DATA payload per packet; backpressure paces the rest. */
    const val DATA_CHUNK_BYTES: Int = 16 * 1024

    /**
     * Whole-file streaming (Kristin, 2026-12-31): one op is
     * the WHOLE ciphertext file, no MMS-sized units and no
     * per-unit stop-and-wait — the v1 shape made a 12 MB
     * video crawl through ~57 sequential chunk cycles.
     * BEGIN v2 (version byte 0x02, flags3 bit 3) carries the
     * transfer id, total bytes, SHA-256 of the ciphertext
     * and the ONE media-key payload (the caption rides
     * inside that key payload, encrypted, exactly as the
     * MMS path — never in the clear here). DATA v2 frames
     * are transport framing only. The receiver streams to a
     * temp file, verifies the hash, inserts once, then
     * final-acks. MMS chunking remains only the fallback.
     */
    const val VERSION_V2: Byte = 0x02

    /** Whole-file ciphertext cap (HD caps are ~7/14 MB). */
    const val MAX_STREAM_BYTES: Int = 16 * 1024 * 1024

    /** DATA v2 payload per packet; backpressure paces the rest. */
    const val DATA_V2_CHUNK_BYTES: Int = 64 * 1024

    private const val VERSION: Byte = 0x01
    private const val SHA256_BYTES: Int = 32
    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
    private const val HEADER_SIZE = 6
    private const val OP_ID_SIZE = 8

    /** `relay-media-` + 16 lowercase hex + `.bin`, nothing else. */
    private val PART_NAME = Regex("^relay-media-[0-9a-f]{16}\\.bin$")

    /** Which ack a [Ack] is: the BEGIN verdict or the final insert verdict. */
    enum class AckPhase(val wire: Byte) {
        BEGIN(0),
        FINAL(1),
        ;

        companion object {
            fun fromWire(wire: Byte): AckPhase? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** Receiver verdict carried by an [Ack]. */
    enum class AckStatus(val wire: Byte) {
        /** BEGIN: send the data. FINAL: inserted (or dedupe hit). */
        OK(0),

        /** BEGIN only: every part already stored; skip data, delivered. */
        ALREADY_HAVE(1),

        /** Refused (not encrypted peer, blocked-shape, malformed): fall back. */
        REFUSED(2),
        ;

        companion object {
            fun fromWire(wire: Byte): AckStatus? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** One part declared in a [Begin]: wire name, ciphertext size, key payload. */
    class Part(
        val name: String,
        val totalBytes: Int,
        val keyPayload: ByteArray,
    )

    class Begin(
        val opId: Long,
        /** Sender's send timestamp: the receiver row's date. */
        val sentAtMs: Long,
        val parts: List<Part>,
    ) {
        val totalBytes: Int get() = parts.sumOf { it.totalBytes }
    }

    class Data(
        val opId: Long,
        val partIndex: Int,
        val offset: Int,
        val bytes: ByteArray,
    )

    data class Ack(val opId: Long, val phase: AckPhase, val status: AckStatus)

    /** Whole-file BEGIN v2: one ciphertext file, one key payload. */
    class BeginV2(
        val opId: Long,
        /** Chunked-transfer id this send replaces (cancel/dedupe). */
        val transferId: String,
        val sentAtMs: Long,
        val partName: String,
        val totalBytes: Int,
        /** SHA-256 of the ciphertext bytes. */
        val sha256: ByteArray,
        val keyPayload: ByteArray,
    )

    class DataV2(
        val opId: Long,
        val offset: Int,
        val bytes: ByteArray,
    )

    fun isPartName(name: String): Boolean = PART_NAME.matches(name)

    /** True for a BEGIN/DATA/ACK/CANCEL packet (header checked). */
    fun isMediaPacket(bytes: ByteArray): Boolean =
        bytes.size >= HEADER_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            (bytes[4] == VERSION || bytes[4] == VERSION_V2) &&
            bytes[5] in byteArrayOf(TYPE_BEGIN, TYPE_DATA, TYPE_ACK, TYPE_CANCEL)

    /** True when [bytes] is a whole-file (v2) media packet. */
    fun isStreamPacket(bytes: ByteArray): Boolean =
        isMediaPacket(bytes) && bytes[4] == VERSION_V2

    fun encodeBegin(begin: Begin): ByteArray {
        require(begin.sentAtMs > 0L)
        require(begin.parts.isNotEmpty() && begin.parts.size <= MAX_PARTS)
        require(begin.totalBytes in 1..MAX_TOTAL_BYTES)
        var size = HEADER_SIZE + OP_ID_SIZE + 8 + 1
        for (part in begin.parts) {
            require(isPartName(part.name))
            require(part.totalBytes in 1..MAX_PART_BYTES)
            require(part.keyPayload.size <= MAX_KEY_PAYLOAD_BYTES)
            size += 1 + part.name.length + 4 + 2 + part.keyPayload.size
        }
        val out = ByteArray(size)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_BEGIN)
        buf.putLong(begin.opId)
        buf.putLong(begin.sentAtMs)
        buf.put(begin.parts.size.toByte())
        for (part in begin.parts) {
            buf.put(part.name.length.toByte())
            buf.put(part.name.toByteArray(Charsets.US_ASCII))
            buf.putInt(part.totalBytes)
            buf.putShort(part.keyPayload.size.toShort())
            buf.put(part.keyPayload)
        }
        return out
    }

    @Suppress("ReturnCount")
    fun decodeBegin(bytes: ByteArray): Begin? {
        if (!hasHeader(bytes, TYPE_BEGIN)) return null
        if (bytes.size < HEADER_SIZE + OP_ID_SIZE + 8 + 1) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.position(HEADER_SIZE)
        val opId = buf.long
        val sentAtMs = buf.long
        if (sentAtMs <= 0L) return null
        val count = buf.get().toInt() and 0xFF
        if (count !in 1..MAX_PARTS) return null
        val parts = mutableListOf<Part>()
        var total = 0
        repeat(count) {
            if (buf.remaining() < 1) return null
            val nameLen = buf.get().toInt() and 0xFF
            if (buf.remaining() < nameLen + 4 + 2) return null
            val nameBytes = ByteArray(nameLen).also { buf.get(it) }
            val name = nameBytes.toString(Charsets.US_ASCII)
            if (!isPartName(name)) return null
            val partBytes = buf.int
            if (partBytes !in 1..MAX_PART_BYTES) return null
            total += partBytes
            if (total > MAX_TOTAL_BYTES) return null
            val keyLen = buf.short.toInt() and 0xFFFF
            if (keyLen > MAX_KEY_PAYLOAD_BYTES || buf.remaining() < keyLen) return null
            val keyPayload = ByteArray(keyLen).also { buf.get(it) }
            parts += Part(name, partBytes, keyPayload)
        }
        if (buf.hasRemaining()) return null
        if (parts.map { it.name }.distinct().size != parts.size) return null
        return Begin(opId, sentAtMs, parts)
    }

    fun encodeData(opId: Long, partIndex: Int, offset: Int, bytes: ByteArray): ByteArray {
        require(partIndex in 0 until MAX_PARTS)
        require(offset >= 0)
        require(bytes.isNotEmpty() && bytes.size <= DATA_CHUNK_BYTES)
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + 1 + 4 + bytes.size)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_DATA)
        buf.putLong(opId)
        buf.put(partIndex.toByte())
        buf.putInt(offset)
        buf.put(bytes)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeData(bytes: ByteArray): Data? {
        if (!hasHeader(bytes, TYPE_DATA)) return null
        val fixed = HEADER_SIZE + OP_ID_SIZE + 1 + 4
        if (bytes.size <= fixed || bytes.size - fixed > DATA_CHUNK_BYTES) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.position(HEADER_SIZE)
        val opId = buf.long
        val partIndex = buf.get().toInt() and 0xFF
        if (partIndex >= MAX_PARTS) return null
        val offset = buf.int
        if (offset < 0) return null
        return Data(opId, partIndex, offset, bytes.copyOfRange(fixed, bytes.size))
    }

    fun encodeBeginV2(begin: BeginV2): ByteArray {
        require(begin.sentAtMs > 0L)
        require(begin.transferId.matches(Regex("[0-9a-f]{16,64}")))
        require(isPartName(begin.partName))
        require(begin.totalBytes in 1..MAX_STREAM_BYTES)
        require(begin.sha256.size == SHA256_BYTES)
        require(begin.keyPayload.size in 1..MAX_KEY_PAYLOAD_BYTES)
        val size = HEADER_SIZE + OP_ID_SIZE + 8 + 1 +
            begin.transferId.length + 1 + begin.partName.length +
            4 + SHA256_BYTES + 2 + begin.keyPayload.size
        val out = ByteArray(size)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_BEGIN, VERSION_V2)
        buf.putLong(begin.opId)
        buf.putLong(begin.sentAtMs)
        buf.put(begin.transferId.length.toByte())
        buf.put(begin.transferId.toByteArray(Charsets.US_ASCII))
        buf.put(begin.partName.length.toByte())
        buf.put(begin.partName.toByteArray(Charsets.US_ASCII))
        buf.putInt(begin.totalBytes)
        buf.put(begin.sha256)
        buf.putShort(begin.keyPayload.size.toShort())
        buf.put(begin.keyPayload)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeBeginV2(bytes: ByteArray): BeginV2? {
        if (!hasHeader(bytes, TYPE_BEGIN, VERSION_V2)) return null
        if (bytes.size < HEADER_SIZE + OP_ID_SIZE + 8 + 1) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.position(HEADER_SIZE)
        val opId = buf.long
        val sentAtMs = buf.long
        if (sentAtMs <= 0L) return null
        val tidLen = buf.get().toInt() and 0xFF
        if (tidLen !in 16..64 || buf.remaining() < tidLen + 1) return null
        val transferId = ByteArray(tidLen).also { buf.get(it) }
            .toString(Charsets.US_ASCII)
        if (!transferId.matches(Regex("[0-9a-f]{16,64}"))) return null
        val nameLen = buf.get().toInt() and 0xFF
        if (buf.remaining() < nameLen + 4 + SHA256_BYTES + 2) return null
        val partName = ByteArray(nameLen).also { buf.get(it) }
            .toString(Charsets.US_ASCII)
        if (!isPartName(partName)) return null
        val totalBytes = buf.int
        if (totalBytes !in 1..MAX_STREAM_BYTES) return null
        val sha256 = ByteArray(SHA256_BYTES).also { buf.get(it) }
        val keyLen = buf.short.toInt() and 0xFFFF
        if (keyLen !in 1..MAX_KEY_PAYLOAD_BYTES ||
            buf.remaining() != keyLen
        ) {
            return null
        }
        val keyPayload = ByteArray(keyLen).also { buf.get(it) }
        return BeginV2(
            opId,
            transferId,
            sentAtMs,
            partName,
            totalBytes,
            sha256,
            keyPayload,
        )
    }

    fun encodeDataV2(opId: Long, offset: Int, bytes: ByteArray): ByteArray {
        require(offset >= 0)
        require(bytes.isNotEmpty() && bytes.size <= DATA_V2_CHUNK_BYTES)
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + 4 + bytes.size)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_DATA, VERSION_V2)
        buf.putLong(opId)
        buf.putInt(offset)
        buf.put(bytes)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeDataV2(bytes: ByteArray): DataV2? {
        if (!hasHeader(bytes, TYPE_DATA, VERSION_V2)) return null
        val fixed = HEADER_SIZE + OP_ID_SIZE + 4
        if (bytes.size <= fixed ||
            bytes.size - fixed > DATA_V2_CHUNK_BYTES
        ) {
            return null
        }
        val buf = ByteBuffer.wrap(bytes)
        buf.position(HEADER_SIZE)
        val opId = buf.long
        val offset = buf.int
        if (offset < 0) return null
        return DataV2(opId, offset, bytes.copyOfRange(fixed, bytes.size))
    }

    fun encodeAck(
        opId: Long,
        phase: AckPhase,
        status: AckStatus,
        version: Byte = VERSION,
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + 2)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_ACK, version)
        buf.putLong(opId)
        buf.put(phase.wire)
        buf.put(status.wire)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeAck(bytes: ByteArray): Ack? {
        if (!hasHeader(bytes, TYPE_ACK) &&
            !hasHeader(bytes, TYPE_ACK, VERSION_V2)
        ) {
            return null
        }
        if (bytes.size != HEADER_SIZE + OP_ID_SIZE + 2) return null
        val phase = AckPhase.fromWire(bytes[HEADER_SIZE + OP_ID_SIZE]) ?: return null
        val status = AckStatus.fromWire(bytes[HEADER_SIZE + OP_ID_SIZE + 1]) ?: return null
        val opId = ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long
        return Ack(opId, phase, status)
    }

    fun encodeCancel(opId: Long, version: Byte = VERSION): ByteArray {
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_CANCEL, version)
        buf.putLong(opId)
        return out
    }

    fun decodeCancel(bytes: ByteArray): Long? {
        if (!hasHeader(bytes, TYPE_CANCEL) &&
            !hasHeader(bytes, TYPE_CANCEL, VERSION_V2)
        ) {
            return null
        }
        if (bytes.size != HEADER_SIZE + OP_ID_SIZE) return null
        return ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long
    }

    /**
     * Kristin 2026-12-31 — receiver-initiated transfer cancel
     * over the established direct channel: the whole chunked
     * transfer id, not one op, so the sender stops the
     * in-flight chunk AND never starts the next one, with
     * zero SMS. Rides TYPE_CANCEL with a zero op id plus the
     * tid; an older build's [decodeCancel] rejects the size
     * and drops it, so the SMS chunk-cancel remains the
     * fallback for old peers / no channel.
     */
    fun encodeTransferCancel(transferId: String): ByteArray {
        val tid = transferId.lowercase()
        require(tid.matches(Regex("[0-9a-f]{16,64}")))
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + tid.length)
        val buf = ByteBuffer.wrap(out)
        writeHeader(buf, TYPE_CANCEL)
        buf.putLong(0L)
        buf.put(tid.toByteArray(Charsets.US_ASCII))
        return out
    }

    fun decodeTransferCancel(bytes: ByteArray): String? {
        if (!hasHeader(bytes, TYPE_CANCEL)) return null
        if (bytes.size <= HEADER_SIZE + OP_ID_SIZE) return null
        if (ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long != 0L) {
            return null
        }
        val tid = bytes.copyOfRange(HEADER_SIZE + OP_ID_SIZE, bytes.size)
            .toString(Charsets.US_ASCII)
        return tid.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }
    }

    private fun writeHeader(
        buf: ByteBuffer,
        type: Byte,
        version: Byte = VERSION,
    ) {
        buf.put(MAGIC)
        buf.put(version)
        buf.put(type)
    }

    private fun hasHeader(
        bytes: ByteArray,
        type: Byte,
        version: Byte = VERSION,
    ): Boolean =
        bytes.size >= HEADER_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == version &&
            bytes[5] == type
}
