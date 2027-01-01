/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.direct

/**
 * Relay direct groups (Kristin 2027-01-01): one encrypted
 * group fragment set carried over a member's already-open
 * 1:1 direct channel instead of SMS fragments to that
 * member. The packet carries the SAME sender-key ciphertext
 * fragments the SMS path fans out — group encryption,
 * authentication, reassembly and dedupe are unchanged; only
 * the transport differs per member. A member whose channel
 * is down, or an old build that drops this unknown type and
 * never acks, gets exactly one encrypted SMS fragment set
 * (the ack is the capability gate, like direct texts,
 * reactions and mutations). The receiver acks only after
 * the set reassembled and decrypted, so a direct copy and
 * an SMS fallback of the same set dedupe on the fragment
 * message id either way round.
 *
 * Wire form (RLYH header family, types after reaction
 * 0x1D/0x1E): type 0x1F group fragments, 0x20 ack.
 * Fragments are newline-joined (the fragment charset has no
 * newline), strict UTF-8, capped.
 */
object DirectGroupCodec {

    const val TYPE_GROUP_FRAGMENTS: Byte = 0x1F
    const val TYPE_ACK: Byte = 0x20

    private const val HEADER_SIZE = 6
    private const val VERSION: Byte = 0x01
    private val MAGIC = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** Fragment-set cap: a long group text stays well under this. */
    const val MAX_FRAGMENTS_BYTES: Int = 256 * 1024

    data class GroupFragments(
        val opId: Long,
        val fragments: List<String>,
    )

    fun encodeGroupFragments(opId: Long, fragments: List<String>): ByteArray? {
        if (fragments.isEmpty() || fragments.any { it.isBlank() || '\n' in it }) {
            return null
        }
        val body = fragments.joinToString("\n").toByteArray(Charsets.UTF_8)
        if (body.size > MAX_FRAGMENTS_BYTES) return null
        val out = ByteArray(HEADER_SIZE + 8 + body.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_GROUP_FRAGMENTS
        writeLong(out, HEADER_SIZE, opId)
        body.copyInto(out, HEADER_SIZE + 8)
        return out
    }

    fun decodeGroupFragments(packet: ByteArray): GroupFragments? {
        val bodyBytes = packet.size - HEADER_SIZE - 8
        val body = if (
            hasHeader(packet, TYPE_GROUP_FRAGMENTS) &&
            bodyBytes in 1..MAX_FRAGMENTS_BYTES
        ) {
            strictUtf8(packet.copyOfRange(HEADER_SIZE + 8, packet.size))
        } else {
            null
        }
        val fragments = body?.split('\n')
        return if (fragments != null && fragments.none { it.isBlank() }) {
            GroupFragments(readLong(packet, HEADER_SIZE), fragments)
        } else {
            null
        }
    }

    fun encodeAck(opId: Long): ByteArray {
        val out = ByteArray(HEADER_SIZE + 8)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = TYPE_ACK
        writeLong(out, HEADER_SIZE, opId)
        return out
    }

    fun decodeAck(packet: ByteArray): Long? {
        if (!hasHeader(packet, TYPE_ACK)) return null
        if (packet.size != HEADER_SIZE + 8) return null
        return readLong(packet, HEADER_SIZE)
    }

    private fun hasHeader(packet: ByteArray, type: Byte): Boolean =
        packet.size >= HEADER_SIZE &&
            packet.copyOfRange(0, 4).contentEquals(MAGIC) &&
            packet[4] == VERSION &&
            packet[5] == type

    private fun strictUtf8(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun writeLong(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            out[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }

    private fun readLong(packet: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (packet[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
