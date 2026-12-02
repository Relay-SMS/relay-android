/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 73 — last active / presence (Relay-to-Relay, data SMS):
 * the "last viewed this thread" packet, the boot-ping fix. One
 * 15-byte frame on the handshake port: the 6-byte `RLYH` header
 * with a new type byte (`0x0D`) plus an 8-byte big-endian epoch
 * millis — the last time the sender viewed the 1:1 thread with
 * the receiver.
 *
 * Why a NEW frame, not a timestamp on the presence packet
 * ([PresencePacket]): the 7-byte presence frame has no room for
 * a timestamp, and extending it would change its length and
 * break its exact-size decode, so a 1:1 peer would stop parsing
 * old frames. The last-viewed frame leaves the presence frame
 * byte-identical — and an old build drops the unknown `0x0D`
 * type silently on the data-SMS path (its [E2eHandshake.decode]
 * returns null), so the boot answer still works as "reachable"
 * for them (the STOP still goes out), and only the timestamp
 * is missing: the hub then falls back to the "don't stamp"
 * protection ([PresenceManager.isBootAnswer]) instead of
 * stamping the arrival time.
 *
 * The frame travels ONLY with a boot answer
 * ([BootStatusResponder]): the responder sends it right after
 * the STOP, carrying the persisted last-viewed time for that
 * thread ([com.relay.sms.data.local.datastore.LastViewedStore]).
 * A thread the sender never viewed sends no frame — there is
 * nothing to report. The receiver records the REPORTED time
 * as last-seen ([PresenceManager.recordReportedLastSeen]),
 * never the arrival time.
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * the presence packet (see [PresencePacket]).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object LastViewedPacket {

    /** The last-viewed packet type byte (1:1 "last viewed this thread"). */
    const val TYPE_LAST_VIEWED: Byte = 0x0D

    /** Total size of a last-viewed packet, in bytes (header + timestamp). */
    const val LAST_VIEWED_SIZE: Int = 15

    private const val HEADER_SIZE: Int = 6
    private const val TIMESTAMP_BYTES: Int = 8
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /**
     * Encode a last-viewed packet (15 bytes): the header plus
     * the 8-byte big-endian epoch millis the sender last viewed
     * the thread. Data SMS only, on the handshake port.
     */
    fun encode(viewedAtMs: Long): ByteArray {
        return ByteArray(LAST_VIEWED_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_LAST_VIEWED
            for (i in 0 until TIMESTAMP_BYTES) {
                this[HEADER_SIZE + i] = (viewedAtMs ushr (56 - 8 * i)).toByte()
            }
        }
    }

    /**
     * Decode a last-viewed packet: exactly [LAST_VIEWED_SIZE]
     * bytes with our magic, version and type. Returns the
     * reported last-viewed epoch millis, or null when these
     * bytes are not a last-viewed packet (any other packet, or
     * garbage — the caller falls through to the next decode).
     * Never throws on input.
     */
    fun decode(bytes: ByteArray): Long? {
        val isLastViewed = bytes.size == LAST_VIEWED_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_LAST_VIEWED
        if (!isLastViewed) return null
        var viewedAtMs = 0L
        for (i in 0 until TIMESTAMP_BYTES) {
            viewedAtMs = viewedAtMs shl 8 or (bytes[HEADER_SIZE + i].toLong() and 0xFF)
        }
        return viewedAtMs
    }
}
