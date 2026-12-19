/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer
import java.util.UUID

/**
 * Round 69 — group read receipts (Relay-to-Relay, data SMS):
 * the "read up to" packet for a group. One 30-byte frame on
 * the handshake port: the 6-byte `RLYH` header with a new type
 * byte (`0x08`), the 16-byte group id (the same id group typing
 * carries, [E2eGroupWireFormat.deriveGroupIdHex]), and an
 * 8-byte big-endian epoch-millis timestamp: every outgoing
 * message in the receiver's group thread dated at or before it
 * has been read by the sender.
 *
 * A NEW type, not an extension of the 1:1 `0x07` frame
 * ([ReadReceiptPacket]): extending `0x07` with a group id
 * would change its length and break its exact-size decode, so
 * a 1:1 peer would stop parsing old frames. The group frame
 * leaves the 1:1 frame byte-identical — a 1:1 peer parses old
 * frames exactly as before, and an old build drops the unknown
 * `0x08` type silently on the data-SMS path (its
 * [E2eHandshake.decode] returns null), so group receipts
 * degrade to "Delivered" against a peer that has not updated
 * yet. The sender's address says WHO read (the data-SMS origin
 * address); the group id says WHICH group — the same split as
 * group typing ([E2eHandshake.HandshakePacket.GroupTyping]).
 *
 * Like the 1:1 frame, "read up to" instead of a per-message id:
 * the receiver stamps its outgoing messages with `date <=` the
 * receipt time as read (see [com.relay.sms.data.local.db.dao
 * .MessageDao.markOutgoingReadUpTo]), so no message-id mapping
 * has to survive the wire. Only the first read is kept: later
 * receipts never rewrite an earlier `read_at`, so the bubble
 * shows when a member FIRST read it — and the per-member
 * watermark itself is kept in [com.relay.sms.data.local
 * .datastore.GroupReadReceiptStore], keyed by (conversation,
 * member), so a later per-member display ("who read") has the
 * data without a new wire format. Data SMS only, never `RLYH:`
 * text, for the same reason as the 1:1 receipt (see
 * [ReadReceiptPacket]).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object GroupReadReceiptPacket {

    /** The group read-receipt packet type byte. */
    const val TYPE_GROUP_READ_RECEIPT: Byte = 0x08

    /** Total size of a legacy group receipt, in bytes (header + group id + timestamp). */
    const val GROUP_READ_RECEIPT_SIZE: Int = 30

    /** V2 size: legacy frame + the newest readable message's UUID. */
    const val GROUP_READ_RECEIPT_ID_SIZE: Int = 46

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val VERSION: Byte = 0x01
    private const val VERSION_ID: Byte = 0x02

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group read receipt: which group, read up to when. */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** Every outgoing message dated at or before this was read. */
        val readUpToMs: Long,
        /** V2: the exact newest readable message, when carried. */
        val e2eMessageId: String? = null,
    )

    /**
     * Encode a group read-receipt packet (30 bytes): the header,
     * the 16-byte group id, and the "read up to" timestamp,
     * big-endian. Data SMS only, on the handshake port. The
     * group id must be well-formed ([E2eGroupWireFormat
     * .isValidGroupIdHex]); anything else is a caller bug, not a
     * packet worth sending.
     */
    fun encode(groupIdHex: String, readUpToMs: Long, e2eMessageId: String? = null): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        val uuid = e2eMessageId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val size = if (uuid == null) GROUP_READ_RECEIPT_SIZE else GROUP_READ_RECEIPT_ID_SIZE
        return ByteArray(size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = if (uuid == null) VERSION else VERSION_ID
            this[5] = TYPE_GROUP_READ_RECEIPT
            groupId.copyInto(this, HEADER_SIZE)
            ByteBuffer.wrap(this, HEADER_SIZE + GROUP_ID_BYTES, Long.SIZE_BYTES).putLong(readUpToMs)
            if (uuid != null) {
                ByteBuffer.wrap(this, HEADER_SIZE + GROUP_ID_BYTES + Long.SIZE_BYTES, 16)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
            }
        }
    }

    /**
     * Decode a group read-receipt packet: exactly
     * [GROUP_READ_RECEIPT_SIZE] bytes with our magic, version
     * and type. Returns the group id and the "read up to"
     * timestamp, or null when these bytes are not a group read
     * receipt (any other packet — including the 14-byte 1:1
     * receipt — or garbage; the caller falls through to the
     * next decode). Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val legacy = bytes.size == GROUP_READ_RECEIPT_SIZE && bytes[4] == VERSION
        val withId = bytes.size == GROUP_READ_RECEIPT_ID_SIZE && bytes[4] == VERSION_ID
        val isReceipt = (legacy || withId) &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[5] == TYPE_GROUP_READ_RECEIPT
        if (!isReceipt) return null
        val uuid = if (withId) {
            val buffer = ByteBuffer.wrap(
                bytes,
                HEADER_SIZE + GROUP_ID_BYTES + Long.SIZE_BYTES,
                16,
            )
            UUID(buffer.long, buffer.long).toString()
        } else {
            null
        }
        return Decoded(
            groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
            readUpToMs = ByteBuffer.wrap(bytes, HEADER_SIZE + GROUP_ID_BYTES, Long.SIZE_BYTES).long,
            e2eMessageId = uuid,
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
