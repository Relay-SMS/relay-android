/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer

/**
 * Profile delivery acknowledgment (type `0x13`): the receiver
 * confirms it applied the profile packet AND holds the avatar
 * thumbnail file for its hash (or the profile carries no
 * avatar). The sender retries an unacknowledged profile with
 * backoff instead of fire-and-forget — a lost chunk burst
 * previously stranded the old avatar forever, because every
 * suppression window (burst dedupe, announce-once, request
 * throttle, repair cap) assumed a delivery nobody verified.
 *
 * Frame: [RLYH:4][version:1][type:1=0x13][updated at:8][avatar hash:8]
 * — the stamp and hash of the profile being acknowledged, hash
 * all-zeroes for a no-avatar profile. Old builds drop the
 * unknown type silently; the sender's bounded retry then simply
 * expires, exactly the old behavior.
 */
object ProfileAckPacket {

    /** The profile-ack packet type byte. */
    const val TYPE_PROFILE_ACK: Byte = 0x13

    /** Exact frame size: header + timestamp + hash. */
    const val PACKET_BYTES: Int = 22

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val AVATAR_HASH_OFFSET: Int = HEADER_SIZE + Long.SIZE_BYTES
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded acknowledgment: which profile the receiver holds. */
    data class Decoded(
        val updatedAtMs: Long,
        val avatarHashHex: String?,
    )

    fun encode(updatedAtMs: Long, avatarHashHex: String?): ByteArray {
        val hashBytes = avatarHashHex?.let {
            require(it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }) {
                "avatar hash must be 16 lowercase hex chars"
            }
            ByteArray(8) { i -> it.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } ?: ByteArray(8)
        return ByteArray(PACKET_BYTES).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PROFILE_ACK
            ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES).putLong(updatedAtMs)
            hashBytes.copyInto(this, AVATAR_HASH_OFFSET)
        }
    }

    fun decode(bytes: ByteArray): Decoded? {
        val isAck = bytes.size == PACKET_BYTES &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE_ACK
        if (!isAck) return null
        val hash = bytes.copyOfRange(AVATAR_HASH_OFFSET, PACKET_BYTES)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return Decoded(
            updatedAtMs = ByteBuffer.wrap(bytes, UPDATED_AT_OFFSET, Long.SIZE_BYTES).long,
            avatarHashHex = hash.takeIf { it != "0000000000000000" },
        )
    }
}
