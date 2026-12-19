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
 * Round 68 — read receipts (Relay-to-Relay, data SMS): the
 * "read up to" packet. One 14-byte frame on the handshake port,
 * the same shape as the typing frame ([E2eHandshake
 * .encodeTyping]) — the 6-byte `RLYH` header with a new type
 * byte (`0x07`) plus an 8-byte big-endian epoch-millis
 * timestamp: every outgoing message in the sender's 1:1 thread
 * dated at or before it has been read.
 *
 * "Read up to" instead of a per-message id: the sender marks
 * its outgoing messages with `date <=` the receipt time as
 * read (see [com.relay.sms.data.local.db.dao.MessageDao
 * .markOutgoingReadUpTo]), so no message-id mapping has to
 * survive the wire — and a receipt sent from a clock a little
 * behind the sender's still covers everything the reader
 * actually saw, because the reader stamps `max(now, newest
 * message date)` (see the thread ViewModel). Only the first
 * read is kept: later receipts never rewrite an earlier
 * `read_at`, so the bubble shows when the peer FIRST read it.
 *
 * The type lives here, not in [E2eHandshake]: the handshake
 * codec is owned by another slice, and a read receipt is
 * decoded by [E2eHandshakeHandler] before the handshake decode
 * runs — an old build drops the unknown `0x07` type silently
 * on the data-SMS path (its [E2eHandshake.decode] returns
 * null), so read receipts degrade to "Delivered" against a
 * peer that has not updated yet. Data SMS only, never `RLYH:`
 * text: a transient signal is not worth a real SMS segment,
 * and a 14-byte text packet would fall through an old build's
 * handshake gate and surface as a visible gibberish bubble —
 * the same reason typing and presence never travel as text.
 *
 * 1:1 only: the frame carries no group id. A group "read"
 * needs per-member tracking (who read what), which round 69
 * builds as its own frame ([GroupReadReceiptPacket], type
 * `0x08` — the group id plus the timestamp) with the
 * per-member watermarks kept in [com.relay.sms.data.local
 * .datastore.GroupReadReceiptStore].
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ReadReceiptPacket {

    /** The read-receipt packet type byte (1:1 "read up to"). */
    const val TYPE_READ_RECEIPT: Byte = 0x07

    /** Total size of a legacy read-receipt packet, in bytes (header + timestamp). */
    const val READ_RECEIPT_SIZE: Int = 14

    /** V2 size: header + timestamp + the newest readable message's UUID. */
    const val READ_RECEIPT_ID_SIZE: Int = 30

    private const val HEADER_SIZE: Int = 6
    private const val VERSION: Byte = 0x01
    private const val VERSION_ID: Byte = 0x02

    /** A decoded receipt: watermark plus, on v2, the exact message read. */
    data class Decoded(val readUpToMs: Long, val e2eMessageId: String? = null)

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /**
     * Encode a read-receipt packet (14 bytes): the header plus
     * the "read up to" timestamp, big-endian. Data SMS only, on
     * the handshake port.
     */
    fun encode(readUpToMs: Long, e2eMessageId: String? = null): ByteArray {
        val uuid = e2eMessageId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (uuid == null) {
            return ByteArray(READ_RECEIPT_SIZE).apply {
                MAGIC.copyInto(this, 0)
                this[4] = VERSION
                this[5] = TYPE_READ_RECEIPT
                ByteBuffer.wrap(this, HEADER_SIZE, Long.SIZE_BYTES).putLong(readUpToMs)
            }
        }
        // V2 (2026-12-18): the watermark alone stopped matching
        // the sender's outgoing row — the reader's incoming date
        // is the carrier timestamp (whole seconds), the sender's
        // outgoing date is exact millis, so `date <= watermark`
        // missed by under a second and Read never showed. The
        // UUID names the exact newest readable message; the
        // receiver marks up to ITS row. Still one data SMS.
        return ByteArray(READ_RECEIPT_ID_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION_ID
            this[5] = TYPE_READ_RECEIPT
            ByteBuffer.wrap(this, HEADER_SIZE, Long.SIZE_BYTES).putLong(readUpToMs)
            ByteBuffer.wrap(this, HEADER_SIZE + Long.SIZE_BYTES, 16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
        }
    }

    /**
     * Decode a read-receipt packet: exactly [READ_RECEIPT_SIZE]
     * bytes with our magic, version and type. Returns the "read
     * up to" timestamp, or null when these bytes are not a read
     * receipt (any other packet, or garbage — the caller falls
     * through to the next decode). Never throws on input.
     */
    fun decode(bytes: ByteArray): Long? = decodePacket(bytes)?.readUpToMs

    /** Full decode: legacy v1 (watermark only) and v2 (+ message UUID). */
    fun decodePacket(bytes: ByteArray): Decoded? {
        // Length/version first: reading the timestamp before the
        // size check threw on a truncated frame instead of
        // returning null (never throws on input).
        val legacy = bytes.size == READ_RECEIPT_SIZE && bytes[4] == VERSION
        val withId = bytes.size == READ_RECEIPT_ID_SIZE && bytes[4] == VERSION_ID
        val isReceipt = (legacy || withId) &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[5] == TYPE_READ_RECEIPT
        if (!isReceipt) return null
        val readUpToMs = ByteBuffer.wrap(bytes, HEADER_SIZE, Long.SIZE_BYTES).long
        val uuid = if (withId) {
            val buffer = ByteBuffer.wrap(bytes, HEADER_SIZE + Long.SIZE_BYTES, 16)
            UUID(buffer.long, buffer.long).toString()
        } else {
            null
        }
        return Decoded(readUpToMs, uuid)
    }
}
