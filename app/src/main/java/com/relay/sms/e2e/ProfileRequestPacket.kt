/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer

/**
 * Profile refresh request (Relay-to-Relay, data SMS): "send me
 * your current profile if it differs from what I hold." One
 * fixed-size frame on the handshake port: the 6-byte `RLYH`
 * header with type `0x11`, the profile timestamp and avatar
 * hash the requester already holds (zeroes when it holds
 * none), and one flags byte (bit 0: the requester holds the
 * thumbnail file for that hash):
 *
 *     [RLYH:4][version:1][type:1=0x11][known updated at:8][known avatar hash:8][flags:1]
 *
 * Why it exists: a profile change travels as one profile
 * packet plus ~30 avatar-chunk data SMS, best-effort with no
 * acknowledgement. If that burst is lost, the receiver keeps
 * showing the OLD avatar and nothing ever retries — its
 * stored record looks healthy, so the missing-profile repair
 * never fired. Opening the thread now sends this request
 * (throttled): the peer answers with the full profile +
 * chunks only when its profile differs from the known
 * timestamp/hash (or the requester lacks the thumbnail
 * file), and with nothing but the small profile packet when
 * it matches — so the common case costs one data SMS each
 * way, not another chunk burst.
 *
 * An old build drops the unknown `0x11` type silently on the
 * data-SMS path, so the request degrades to no refresh
 * against a peer that has not updated yet. Data SMS only,
 * never `RLYH:` text, like the profile packet itself.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ProfileRequestPacket {

    /** The profile-request packet type byte. */
    const val TYPE_PROFILE_REQUEST: Byte = 0x11

    /** Total size of a profile request packet, in bytes. */
    const val PROFILE_REQUEST_SIZE: Int = 23

    /** Flags bit: the requester holds the thumbnail file for the known hash. */
    const val FLAG_HAS_AVATAR_FILE: Int = 0x01

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val AVATAR_HASH_OFFSET: Int = UPDATED_AT_OFFSET + Long.SIZE_BYTES
    private const val FLAGS_OFFSET: Int = AVATAR_HASH_OFFSET + ProfilePacket.AVATAR_HASH_BYTES
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded profile request: what the requester already holds. */
    data class Decoded(
        /** Timestamp of the profile the requester holds, or 0 when it holds none. */
        val knownUpdatedAtMs: Long,
        /** Avatar hash the requester holds, or null when it holds none. */
        val knownAvatarHashHex: String?,
        /** Whether the requester holds the thumbnail file for [knownAvatarHashHex]. */
        val hasAvatarFile: Boolean,
    )

    /**
     * Encode one profile request. [knownAvatarHashHex] must be
     * 16 lowercase hex chars or null (the [ProfilePacket]
     * hash shape); anything else is a caller bug.
     */
    fun encode(
        knownUpdatedAtMs: Long,
        knownAvatarHashHex: String?,
        hasAvatarFile: Boolean,
    ): ByteArray {
        val hashBytes = knownAvatarHashHex?.let {
            require(
                it.length == ProfilePacket.AVATAR_HASH_BYTES * 2 &&
                    it.all { c -> c in '0'..'9' || c in 'a'..'f' },
            ) {
                "avatar hash must be 16 lowercase hex chars"
            }
            ByteArray(ProfilePacket.AVATAR_HASH_BYTES) { i ->
                it.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } ?: ByteArray(ProfilePacket.AVATAR_HASH_BYTES)
        return ByteArray(PROFILE_REQUEST_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PROFILE_REQUEST
            ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES)
                .putLong(knownUpdatedAtMs)
            hashBytes.copyInto(this, AVATAR_HASH_OFFSET)
            this[FLAGS_OFFSET] =
                if (hasAvatarFile) FLAG_HAS_AVATAR_FILE.toByte() else 0
        }
    }

    /**
     * Decode one profile request: exactly
     * [PROFILE_REQUEST_SIZE] bytes with our magic, version and
     * type. An all-zero hash decodes as null. Unknown flag
     * bits are ignored. Returns null for anything else; never
     * throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val isRequest = bytes.size == PROFILE_REQUEST_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE_REQUEST
        if (!isRequest) return null
        val hashBytes = bytes.copyOfRange(
            AVATAR_HASH_OFFSET,
            AVATAR_HASH_OFFSET + ProfilePacket.AVATAR_HASH_BYTES,
        )
        val hashHex = hashBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return Decoded(
            knownUpdatedAtMs = ByteBuffer.wrap(
                bytes,
                UPDATED_AT_OFFSET,
                Long.SIZE_BYTES,
            ).long,
            knownAvatarHashHex = hashHex.takeIf { it != "0000000000000000" },
            hasAvatarFile = bytes[FLAGS_OFFSET].toInt() and FLAG_HAS_AVATAR_FILE != 0,
        )
    }
}
