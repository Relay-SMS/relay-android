/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.nio.ByteBuffer

/**
 * Edit/delete-for-everyone over the direct channel
 * (Kristin, 2026-12-28). The mutation payload is the
 * exact bytes the encrypted SMS path carries; the
 * channel's DTLS session, whose fingerprint arrived
 * inside the Olm-encrypted signal, is the
 * authentication. The receiver applies through the
 * same applier as the SMS path, whose same-revision
 * replay is idempotent, so an ack timeout followed by
 * the one SMS fallback cannot double-apply.
 *
 * An older direct build drops the unknown packet type
 * and never acks; the sender then falls back to the
 * encrypted SMS packet exactly once. That ack gate is
 * the capability gate: no mutation is ever claimed
 * delivered on direct without the peer's ack.
 */
object DirectMutationCodec {

    const val TYPE_MUTATION: Byte = 0x13
    const val TYPE_ACK: Byte = 0x14

    private const val VERSION: Byte = 0x01
    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
    private const val HEADER_SIZE = 6
    private const val OP_ID_SIZE = 8
    private const val MAX_PAYLOAD_BYTES = 8_192

    data class Mutation(
        val opId: Long,
        val isDelete: Boolean,
        val payload: ByteArray,
    )

    fun encodeMutation(opId: Long, isDelete: Boolean, payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= MAX_PAYLOAD_BYTES)
        val out = ByteArray(HEADER_SIZE + OP_ID_SIZE + 1 + payload.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_MUTATION
        ByteBuffer.wrap(out, HEADER_SIZE, OP_ID_SIZE).putLong(opId)
        out[HEADER_SIZE + OP_ID_SIZE] = if (isDelete) 1 else 0
        payload.copyInto(out, HEADER_SIZE + OP_ID_SIZE + 1)
        return out
    }

    @Suppress("ReturnCount")
    fun decodeMutation(bytes: ByteArray): Mutation? {
        if (!hasHeader(bytes, TYPE_MUTATION)) return null
        val payloadStart = HEADER_SIZE + OP_ID_SIZE + 1
        if (bytes.size <= payloadStart) return null
        if (bytes.size - payloadStart > MAX_PAYLOAD_BYTES) return null
        val flag = bytes[HEADER_SIZE + OP_ID_SIZE]
        if (flag != 0.toByte() && flag != 1.toByte()) return null
        return Mutation(
            opId = ByteBuffer.wrap(bytes, HEADER_SIZE, OP_ID_SIZE).long,
            isDelete = flag == 1.toByte(),
            payload = bytes.copyOfRange(payloadStart, bytes.size),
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
