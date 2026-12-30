/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.nio.ByteBuffer

/**
 * One 1:1 encrypted text over the direct channel (Slice 1,
 * Kristin 2026-12-29). The payload is the exact identified /
 * reply envelope bytes the encrypted SMS path carries as its
 * plaintext — the stable UUID inside is the dedupe key, so an
 * ack timeout followed by the one SMS fallback (or a late SMS
 * copy of a direct-delivered text) inserts exactly once. The
 * channel's DTLS session, whose fingerprint arrived inside the
 * Olm-encrypted signal, is the authentication, exactly as for
 * [DirectMutationCodec].
 *
 * Type bytes: [TYPE_TEXT] 0x15 and [TYPE_TEXT_ACK] 0x16 are
 * free in both namespaces that share this header — the SMS
 * handshake/data packets end at 0x14 (profile avatar sub-chunk)
 * and the direct packets at 0x14 (mutation ack). An older
 * direct build drops the unknown types and never acks; the
 * sender then falls back to the encrypted SMS fragments
 * exactly once. That ack gate is also the capability gate's
 * backstop: no text is ever claimed delivered on direct
 * without the peer's ack, which the receiver sends only after
 * the durable insert (or a dedupe hit on the same UUID).
 */
object DirectTextCodec {

    const val TYPE_TEXT: Byte = 0x15
    const val TYPE_TEXT_ACK: Byte = 0x16

    /** Envelope payload cap: the 8,000-char text cap in worst-case UTF-8, plus slack. */
    const val MAX_PAYLOAD_BYTES: Int = 40_960

    private const val VERSION: Byte = 0x01
    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
    private const val HEADER_SIZE = 6
    private const val OP_ID_SIZE = 8
    private const val SENT_AT_SIZE = 8
    private const val KIND_SIZE = 1
    private const val FIXED_SIZE = HEADER_SIZE + OP_ID_SIZE + SENT_AT_SIZE + KIND_SIZE

    /** Which envelope [Text.payload] holds, mirroring the SMS payload types. */
    enum class Kind(val wire: Byte) {
        IDENTIFIED(0),
        REPLY(1),
        ;

        companion object {
            fun fromWire(wire: Byte): Kind? = entries.firstOrNull { it.wire == wire }
        }
    }

    data class Text(
        val opId: Long,
        /** Sender's send timestamp: the receiver row's date (disappearing + ordering). */
        val sentAtMs: Long,
        val kind: Kind,
        val payload: ByteArray,
    )

    fun encodeText(opId: Long, sentAtMs: Long, kind: Kind, payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= MAX_PAYLOAD_BYTES)
        require(sentAtMs > 0L)
        val out = ByteArray(FIXED_SIZE + payload.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_TEXT
        ByteBuffer.wrap(out, HEADER_SIZE, OP_ID_SIZE).putLong(opId)
        ByteBuffer.wrap(out, HEADER_SIZE + OP_ID_SIZE, SENT_AT_SIZE).putLong(sentAtMs)
        out[FIXED_SIZE - KIND_SIZE] = kind.wire
        payload.copyInto(out, FIXED_SIZE)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeText(bytes: ByteArray): Text? {
        if (!hasHeader(bytes, TYPE_TEXT)) return null
        if (bytes.size <= FIXED_SIZE) return null
        if (bytes.size - FIXED_SIZE > MAX_PAYLOAD_BYTES) return null
        val sentAtMs = ByteBuffer.wrap(bytes, HEADER_SIZE + OP_ID_SIZE, SENT_AT_SIZE).long
        if (sentAtMs <= 0L) return null
        val kind = Kind.fromWire(bytes[FIXED_SIZE - KIND_SIZE]) ?: return null
        return Text(
            opId = ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long,
            sentAtMs = sentAtMs,
            kind = kind,
            payload = bytes.copyOfRange(FIXED_SIZE, bytes.size),
        )
    }

    fun encodeAck(opId: Long): ByteArray {
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_TEXT_ACK
        ByteBuffer.wrap(out, HEADER_SIZE, OP_ID_SIZE).putLong(opId)
        return out
    }

    fun decodeAck(bytes: ByteArray): Long? {
        if (!hasHeader(bytes, TYPE_TEXT_ACK)) return null
        if (bytes.size != HEADER_SIZE + OP_ID_SIZE) return null
        return ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long
    }

    private fun hasHeader(bytes: ByteArray, type: Byte): Boolean =
        bytes.size >= HEADER_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == type
}
