/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 67 — last active / presence (Relay-to-Relay, data SMS):
 * the "viewing thread" packet. One 7-byte frame on the handshake
 * port, the same shape as the typing frame ([E2eHandshake
 * .encodeTyping]) — the 6-byte `RLYH` header with a new type byte
 * (`0x06`) plus one state byte: `0x01` while the sender is viewing
 * the thread, `0x00` when they left it.
 *
 * The type lives here, not in [E2eHandshake]: the handshake codec
 * is owned by another round-67 slice, and a presence packet is
 * decoded by [E2eHandshakeHandler] before the handshake decode
 * runs — an old build drops the unknown `0x06` type silently on
 * the data-SMS path (its [E2eHandshake.decode] returns null), so
 * presence degrades to "no status" against a peer that has not
 * updated yet. Data SMS only, never `RLYH:` text: a transient
 * signal is not worth a real SMS segment, and a 7-byte text packet
 * would fall through an old build's handshake gate (which only
 * swallows 70- and 102-byte texts) and surface as a visible
 * gibberish bubble — the same reason typing never travels as
 * text.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object PresencePacket {

    /** The presence packet type byte (1:1 "viewing thread"). */
    const val TYPE_PRESENCE: Byte = 0x06

    /** Total size of a presence packet, in bytes (header + state). */
    const val PRESENCE_SIZE: Int = 7

    private const val HEADER_SIZE: Int = 6
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /**
     * Encode a presence packet (7 bytes): the header plus one
     * state byte — `0x01` while the sender is viewing the thread,
     * `0x00` when they left it. Data SMS only, on the handshake
     * port.
     */
    fun encode(viewing: Boolean): ByteArray {
        return ByteArray(PRESENCE_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PRESENCE
            this[HEADER_SIZE] = if (viewing) 0x01 else 0x00
        }
    }

    /**
     * Decode a presence packet: exactly [PRESENCE_SIZE] bytes
     * with our magic, version and type. Returns the viewing state,
     * or null when these bytes are not a presence packet (any
     * other packet, or garbage — the caller falls through to the
     * handshake decode). The state byte reads leniently — only
     * `0x01` means viewing, anything else means stopped — so a
     * future state value degrades to "stopped" instead of
     * breaking decoding. Never throws on input.
     */
    fun decode(bytes: ByteArray): Boolean? {
        val isPresence = bytes.size == PRESENCE_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PRESENCE
        return if (isPresence) bytes[HEADER_SIZE].toInt() == 0x01 else null
    }
}
