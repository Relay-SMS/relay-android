/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 73 — group presence (Relay-to-Relay, data SMS): the
 * group variant of the 1:1 last-viewed packet
 * ([LastViewedPacket]). One 31-byte frame on the handshake
 * port: the 6-byte `RLYH` header with a new type byte (`0x0E`),
 * the 16-byte group id (the same id group presence and the
 * group read receipt carry,
 * [E2eGroupWireFormat.deriveGroupIdHex]), and an 8-byte
 * big-endian epoch millis — the last time the sender viewed
 * that group thread.
 *
 * A NEW type, not an extension of the 1:1 `0x0D` frame
 * ([LastViewedPacket]): the 1:1 frame carries no group id, and
 * extending it would change its length and break its
 * exact-size decode. The group frame leaves the 1:1 frame
 * byte-identical — and an old build drops the unknown `0x0E`
 * type silently on the data-SMS path (its [E2eHandshake.decode]
 * returns null), so the group boot answer still works as
 * "reachable" for them (the group STOP still goes out), and
 * only the timestamp is missing: the hub then falls back to
 * the "don't stamp" protection
 * ([PresenceManager.isGroupBootAnswer]) instead of stamping
 * the arrival time.
 *
 * The frame travels ONLY with a group boot answer
 * ([BootStatusResponder]): the responder sends it right after
 * the group STOP, to every member, carrying the persisted
 * last-viewed time for that group thread
 * ([com.relay.sms.data.local.datastore.LastViewedStore]). A
 * group the sender never viewed sends no frame. The receiver
 * records the REPORTED time as that member's group last-seen
 * ([PresenceManager.recordReportedGroupLastSeen]), never the
 * arrival time. The sender's address says WHO viewed; the
 * group id says WHICH group — the same split as group
 * presence ([GroupPresencePacket]).
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * the 1:1 last-viewed packet (see [LastViewedPacket]).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object GroupLastViewedPacket {

    /** The group last-viewed packet type byte. */
    const val TYPE_GROUP_LAST_VIEWED: Byte = 0x0E

    /** Total size of a group last-viewed packet, in bytes (header + group id + timestamp). */
    const val GROUP_LAST_VIEWED_SIZE: Int = 31

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val TIMESTAMP_BYTES: Int = 8
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group last-viewed packet: which group, and when the sender last viewed it. */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** The last time the sender viewed the group thread, epoch millis. */
        val viewedAtMs: Long,
    )

    /**
     * Encode a group last-viewed packet (31 bytes): the header,
     * the 16-byte group id, and the 8-byte big-endian epoch
     * millis the sender last viewed the group thread. Data SMS
     * only, on the handshake port.
     */
    fun encode(groupIdHex: String, viewedAtMs: Long): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        return ByteArray(GROUP_LAST_VIEWED_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_GROUP_LAST_VIEWED
            groupId.copyInto(this, HEADER_SIZE)
            for (i in 0 until TIMESTAMP_BYTES) {
                this[HEADER_SIZE + GROUP_ID_BYTES + i] = (viewedAtMs ushr (56 - 8 * i)).toByte()
            }
        }
    }

    /**
     * Decode a group last-viewed packet: exactly
     * [GROUP_LAST_VIEWED_SIZE] bytes with our magic, version
     * and type. Returns the group id and the reported
     * last-viewed epoch millis, or null when these bytes are
     * not a group last-viewed packet (any other packet — or
     * garbage; the caller falls through to the next decode).
     * Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val isLastViewed = bytes.size == GROUP_LAST_VIEWED_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_GROUP_LAST_VIEWED
        if (!isLastViewed) return null
        var viewedAtMs = 0L
        for (i in 0 until TIMESTAMP_BYTES) {
            viewedAtMs = viewedAtMs shl 8 or
                (bytes[HEADER_SIZE + GROUP_ID_BYTES + i].toLong() and 0xFF)
        }
        return Decoded(
            groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
            viewedAtMs = viewedAtMs,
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
