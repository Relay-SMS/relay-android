/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 71 — boot status check for groups (Relay-to-Relay,
 * data SMS): the group variant of the 1:1 status request
 * ([BootStatusRequestPacket]). One 23-byte frame on the
 * handshake port: the 6-byte `RLYH` header with a new type
 * byte (`0x0A`), the 16-byte group id (the same id group
 * typing and the group read receipt carry,
 * [E2eGroupWireFormat.deriveGroupIdHex]), and one flags byte
 * with the same bits as the 1:1 frame: bit 0 asks for
 * presence, bit 1 asks for read state.
 *
 * A NEW type, not an extension of the 1:1 `0x09` frame
 * ([BootStatusRequestPacket]): the 1:1 frame carries no group
 * id, and extending it would change its length and break its
 * exact-size decode, so a 1:1 peer would stop parsing old
 * frames. The group frame leaves the 1:1 frame byte-identical
 * — a 1:1 peer parses old frames exactly as before, and an
 * old build drops the unknown `0x0A` type silently on the
 * data-SMS path (its [E2eHandshake.decode] returns null), so
 * the group check degrades to "no status" against a peer that
 * has not updated yet. The sender's address says WHO is
 * asking; the group id says WHICH group — the same split as
 * group typing ([E2eHandshake.HandshakePacket.GroupTyping])
 * and the group read receipt ([GroupReadReceiptPacket]).
 *
 * The response reuses the existing packets — no new response
 * packet types — with one deliberate asymmetry (see
 * [BootStatusResponder]): the read half is the group frame
 * ([GroupReadReceiptPacket], `0x08`), which lands on the
 * requester's group thread via the existing receive path; the
 * presence half is a 1:1 STOP ([PresencePacket], `0x06`) to
 * the requester. Presence is a per-PEER signal, not a
 * per-thread one — the STOP says "this member was reachable
 * now" — and a group-scoped presence (who is viewing the
 * group thread) has no defined frame and no display anywhere
 * yet: live group presence does not exist either (see
 * [PresenceManager]), so the boot check cannot invent it
 * here. The STOP stamps the requester's 1:1 last-seen for
 * that member when a 1:1 thread exists, and is dropped
 * silently for a group-only member, exactly like a 1:1 STOP
 * from a peer with no thread. The flags still carry the
 * requester's toggles, so a future group-presence frame can
 * reuse this request unchanged.
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * the 1:1 request (see [BootStatusRequestPacket]).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object GroupBootStatusRequestPacket {

    /** The group boot status request packet type byte. */
    const val TYPE_GROUP_BOOT_STATUS_REQUEST: Byte = 0x0A

    /** Total size of a group boot status request packet, in bytes (header + group id + flags). */
    const val GROUP_BOOT_STATUS_REQUEST_SIZE: Int = 23

    /** Flags bit: the requester wants the member's presence state. */
    const val FLAG_PRESENCE: Int = 0x01

    /** Flags bit: the requester wants the group's read state. */
    const val FLAG_READ: Int = 0x02

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group boot status request: which group, which signals were asked for. */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** The requester wants the member's presence state. */
        val presenceRequested: Boolean,
        /** The requester wants the group's read state. */
        val readRequested: Boolean,
    )

    /**
     * Encode a group boot status request packet (23 bytes):
     * the header, the 16-byte group id, and the flags byte. At
     * least one flag must be set — a request that asks for
     * nothing is a caller bug, not a packet worth sending. Data
     * SMS only, on the handshake port.
     */
    fun encode(groupIdHex: String, presenceRequested: Boolean, readRequested: Boolean): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        require(presenceRequested || readRequested) {
            "a boot status request must ask for at least one signal"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        var flags = 0
        if (presenceRequested) flags = flags or FLAG_PRESENCE
        if (readRequested) flags = flags or FLAG_READ
        return ByteArray(GROUP_BOOT_STATUS_REQUEST_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_GROUP_BOOT_STATUS_REQUEST
            groupId.copyInto(this, HEADER_SIZE)
            this[HEADER_SIZE + GROUP_ID_BYTES] = flags.toByte()
        }
    }

    /**
     * Decode a group boot status request packet: exactly
     * [GROUP_BOOT_STATUS_REQUEST_SIZE] bytes with our magic,
     * version and type. Returns the group id and which signals
     * were asked for, or null when these bytes are not a group
     * status request (any other packet — including the 7-byte
     * 1:1 request — or garbage; the caller falls through to
     * the next decode). Unknown flag bits are ignored, so a
     * future signal degrades to "not asked for" instead of
     * breaking decoding. Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val isRequest = bytes.size == GROUP_BOOT_STATUS_REQUEST_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_GROUP_BOOT_STATUS_REQUEST
        if (!isRequest) return null
        val flags = bytes[HEADER_SIZE + GROUP_ID_BYTES].toInt() and 0xFF
        return Decoded(
            groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
            presenceRequested = flags and FLAG_PRESENCE != 0,
            readRequested = flags and FLAG_READ != 0,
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
