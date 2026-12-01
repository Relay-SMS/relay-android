/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 72 — group presence (Relay-to-Relay, data SMS): the
 * group variant of the 1:1 presence packet ([PresencePacket]).
 * One 23-byte frame on the handshake port: the 6-byte `RLYH`
 * header with a new type byte (`0x0C`), the 16-byte group id
 * (the same id group typing and the group read receipt carry,
 * [E2eGroupWireFormat.deriveGroupIdHex]), and one state byte:
 * `0x01` while the sender is viewing the group thread, `0x00`
 * when they left it.
 *
 * A NEW type, not an extension of the 1:1 `0x06` frame
 * ([PresencePacket]): the 1:1 frame carries no group id, and
 * extending it would change its length and break its
 * exact-size decode, so a 1:1 peer would stop parsing old
 * frames. The group frame leaves the 1:1 frame byte-identical
 * — a 1:1 peer parses old frames exactly as before, and an
 * old build drops the unknown `0x0C` type silently on the
 * data-SMS path (its [E2eHandshake.decode] returns null), so
 * group presence degrades to "no status" against a peer that
 * has not updated yet. The sender's address says WHO is
 * viewing; the group id says WHICH group — the same split as
 * group typing ([E2eHandshake.HandshakePacket.GroupTyping])
 * and the group read receipt ([GroupReadReceiptPacket]).
 *
 * The frame is what the hub forwards to linked devices too:
 * the sync `presence` frame already carries the sender, so a
 * group presence packet becomes one `presence` frame for the
 * group conversation ([PresenceSyncSink.forwardPresence]) with
 * no wire change there — and the `presence_snapshot` backfill
 * carries the group half as entries with a `sender` (see
 * [PresenceManager.applyGroupSnapshot]).
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * the 1:1 presence packet (see [PresencePacket]).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object GroupPresencePacket {

    /** The group presence packet type byte. */
    const val TYPE_GROUP_PRESENCE: Byte = 0x0C

    /** Total size of a group presence packet, in bytes (header + group id + state). */
    const val GROUP_PRESENCE_SIZE: Int = 23

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group presence packet: which group, and whether the sender is viewing it. */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** True while the sender is viewing the group thread, false when they left it. */
        val viewing: Boolean,
    )

    /**
     * Encode a group presence packet (23 bytes): the header,
     * the 16-byte group id, and the state byte — `0x01` while
     * the sender is viewing the group thread, `0x00` when they
     * left it. Data SMS only, on the handshake port.
     */
    fun encode(groupIdHex: String, viewing: Boolean): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        return ByteArray(GROUP_PRESENCE_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_GROUP_PRESENCE
            groupId.copyInto(this, HEADER_SIZE)
            this[HEADER_SIZE + GROUP_ID_BYTES] = if (viewing) 0x01 else 0x00
        }
    }

    /**
     * Decode a group presence packet: exactly
     * [GROUP_PRESENCE_SIZE] bytes with our magic, version and
     * type. Returns the group id and the viewing state, or null
     * when these bytes are not a group presence packet (any
     * other packet — including the 7-byte 1:1 presence packet —
     * or garbage; the caller falls through to the next decode).
     * The state byte reads leniently — only `0x01` means
     * viewing, anything else means stopped — so a future state
     * value degrades to "stopped" instead of breaking decoding.
     * Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val isPresence = bytes.size == GROUP_PRESENCE_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_GROUP_PRESENCE
        if (!isPresence) return null
        return Decoded(
            groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
            viewing = bytes[HEADER_SIZE + GROUP_ID_BYTES].toInt() == 0x01,
        )
    }

    /** Bytes as lowercase hex, no separator — the group-id form. */
    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** Hex (even length, any case) back to bytes; null when malformed. */
    private fun String.hexToBytes(): ByteArray? {
        if (length % 2 != 0) return null
        return runCatching {
            ByteArray(length / 2) { i ->
                substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}
