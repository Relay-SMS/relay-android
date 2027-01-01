/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.nio.ByteBuffer

/**
 * Reaction (set / change / remove) over the direct channel
 * (Kristin, 2027-01-01): everything else rode Relay direct
 * except reaction emoji, which still spent an SMS. The
 * payload is the exact tapback string the encrypted SMS
 * path carries as its REACTION plaintext; the channel's
 * DTLS session, whose fingerprint arrived inside the
 * Olm-encrypted signal, is the authentication. The
 * receiver folds it through the same tapback fold as the
 * SMS path, which is idempotent for a repeated set/change
 * (already-present) and for a removal, so an ack timeout
 * followed by the one SMS fallback cannot double-apply
 * or double-notify.
 *
 * Type bytes 0x1D/0x1E follow media 0x19-0x1C. An older
 * direct build drops the unknown packet type and never
 * acks; the sender then falls back to the encrypted SMS
 * packet exactly once. That ack gate is the capability
 * gate, exactly as for edit/delete mutations: no reaction
 * is ever claimed delivered on direct without the peer's
 * ack, and a reaction never starts a connection — it
 * rides a channel that is already up or it goes by SMS.
 */
object DirectReactionCodec {

    const val TYPE_REACTION: Byte = 0x1D
    const val TYPE_ACK: Byte = 0x1E

    private const val VERSION: Byte = 0x01
    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
    private const val HEADER_SIZE = 6
    private const val OP_ID_SIZE = 8
    private const val SENT_AT_SIZE = 8

    /** A tapback is one SMS segment; 1 KiB is generous headroom. */
    private const val MAX_TAPBACK_BYTES = 1_024

    data class Reaction(
        val opId: Long,
        val sentAtMs: Long,
        val tapbackBody: String,
    )

    fun encodeReaction(opId: Long, sentAtMs: Long, tapbackBody: String): ByteArray {
        val body = tapbackBody.toByteArray(Charsets.UTF_8)
        require(body.isNotEmpty() && body.size <= MAX_TAPBACK_BYTES)
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + SENT_AT_SIZE + body.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_REACTION
        ByteBuffer.wrap(out, HEADER_SIZE, OP_ID_SIZE).putLong(opId)
        ByteBuffer.wrap(out, HEADER_SIZE + OP_ID_SIZE, SENT_AT_SIZE)
            .putLong(sentAtMs)
        body.copyInto(out, HEADER_SIZE + OP_ID_SIZE + SENT_AT_SIZE)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeReaction(bytes: ByteArray): Reaction? {
        if (!hasHeader(bytes, TYPE_REACTION)) return null
        val bodyStart = HEADER_SIZE + OP_ID_SIZE + SENT_AT_SIZE
        if (bytes.size <= bodyStart) return null
        if (bytes.size - bodyStart > MAX_TAPBACK_BYTES) return null
        val body = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, bodyStart, bytes.size - bodyStart))
                .toString()
        }.getOrNull() ?: return null
        if (body.isBlank()) return null
        return Reaction(
            opId = ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long,
            sentAtMs = ByteBuffer.wrap(bytes, HEADER_SIZE + OP_ID_SIZE, SENT_AT_SIZE).long,
            tapbackBody = body,
        )
    }

    fun encodeAck(opId: Long): ByteArray {
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_ACK
        ByteBuffer.wrap(out, HEADER_SIZE, OP_ID_SIZE).putLong(opId)
        return out
    }

    fun decodeAck(bytes: ByteArray): Long? {
        if (!hasHeader(bytes, TYPE_ACK)) return null
        if (bytes.size != HEADER_SIZE + OP_ID_SIZE) return null
        return ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long
    }

    private fun hasHeader(bytes: ByteArray, type: Byte): Boolean =
        bytes.size >= HEADER_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == type
}
