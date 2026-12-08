/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 70 — boot status check (Relay-to-Relay, data SMS): the
 * "what did I miss while I was off?" request. One 7-byte frame
 * on the handshake port, the same shape as the typing frame
 * ([E2eHandshake.encodeTyping]) — the 6-byte `RLYH` header with
 * a new type byte (`0x09`) plus one flags byte: bit 0 asks for
 * presence (the peer's current viewing / last-seen state), bit 1
 * asks for read state (a fresh 0x07 receipt with the peer's
 * current "read up to"), bit 2 asks for the peer's profile
 * (name/avatar packet — set ONLY by the explicit thread-open
 * profile self-heal when the requester holds no profile record,
 * never by the boot pass: a profile travels when it changes or
 * when asked for, not on every boot answer, 2026-12-08).
 *
 * The flags carry the REQUESTER's toggles, so the responder only
 * sends back the signals the requester wants: a requester with
 * presence off never asks for presence, and a requester with
 * read receipts off never asks for read state. The responder
 * applies its OWN toggles on top (see [BootStatusResponder]) —
 * a signal is reported only when both sides have it on. When
 * both of the requester's toggles are off, no request goes out
 * at all (see [BootStatusRequester]) — the flags would be zero
 * and there would be nothing to ask for.
 *
 * The type lives here, not in [E2eHandshake]: the handshake codec
 * is owned by another slice, and a status request is decoded by
 * [E2eHandshakeHandler] before the handshake decode runs — an
 * old build drops the unknown `0x09` type silently on the
 * data-SMS path (its [E2eHandshake.decode] returns null), so
 * the boot check degrades to "no status" against a peer that
 * has not updated yet. Data SMS only, never `RLYH:` text: a
 * transient signal is not worth a real SMS segment, and a 7-byte
 * text packet would fall through an old build's handshake gate
 * and surface as a visible gibberish bubble — the same reason
 * typing and presence never travel as text.
 *
 * `0x09` here is the RLYH data-SMS type byte. It is NOT the
 * `0x09` of [E2eWireFormat.PayloadType.MEDIA_KEY_REQUEST] —
 * that is the encrypted-payload type inside an `RLY1:` fragment,
 * a different namespace on a different transport.
 *
 * 1:1 only: the frame carries no group id, and the request goes
 * to each encrypted 1:1 peer — groups use the group variant
 * ([GroupBootStatusRequestPacket], round 71), which carries the
 * group id the 1:1 frame cannot. The response reuses the
 * existing `0x06` presence and `0x07` read-receipt packets —
 * no new response packet types.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object BootStatusRequestPacket {

    /** The boot status request packet type byte (1:1 "what did I miss?"). */
    const val TYPE_BOOT_STATUS_REQUEST: Byte = 0x09

    /** Total size of a boot status request packet, in bytes (header + flags). */
    const val BOOT_STATUS_REQUEST_SIZE: Int = 7

    /** Flags bit: the requester wants the peer's presence state. */
    const val FLAG_PRESENCE: Int = 0x01

    /** Flags bit: the requester wants the peer's read state. */
    const val FLAG_READ: Int = 0x02

    /** Flags bit: the requester wants the peer's profile packet. */
    const val FLAG_PROFILE: Int = 0x04

    private const val HEADER_SIZE: Int = 6
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded boot status request: which signals were asked for. */
    data class Decoded(
        /** The requester wants the peer's presence state. */
        val presenceRequested: Boolean,
        /** The requester wants the peer's read state. */
        val readRequested: Boolean,
        /** The requester wants the peer's profile packet. */
        val profileRequested: Boolean = false,
    )

    /**
     * Encode a boot status request packet (7 bytes): the header
     * plus the flags byte. At least one flag must be set — a
     * request that asks for nothing is a caller bug, not a
     * packet worth sending. Data SMS only, on the handshake port.
     */
    fun encode(
        presenceRequested: Boolean,
        readRequested: Boolean,
        profileRequested: Boolean = false,
    ): ByteArray {
        require(presenceRequested || readRequested || profileRequested) {
            "a boot status request must ask for at least one signal"
        }
        var flags = 0
        if (presenceRequested) flags = flags or FLAG_PRESENCE
        if (readRequested) flags = flags or FLAG_READ
        if (profileRequested) flags = flags or FLAG_PROFILE
        return ByteArray(BOOT_STATUS_REQUEST_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_BOOT_STATUS_REQUEST
            this[HEADER_SIZE] = flags.toByte()
        }
    }

    /**
     * Decode a boot status request packet: exactly
     * [BOOT_STATUS_REQUEST_SIZE] bytes with our magic, version
     * and type. Returns which signals were asked for, or null
     * when these bytes are not a status request (any other
     * packet, or garbage — the caller falls through to the next
     * decode). Unknown flag bits are ignored, so a future signal
     * degrades to "not asked for" instead of breaking decoding.
     * Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val isRequest = bytes.size == BOOT_STATUS_REQUEST_SIZE &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_BOOT_STATUS_REQUEST
        if (!isRequest) return null
        val flags = bytes[HEADER_SIZE].toInt() and 0xFF
        return Decoded(
            presenceRequested = flags and FLAG_PRESENCE != 0,
            readRequested = flags and FLAG_READ != 0,
            profileRequested = flags and FLAG_PROFILE != 0,
        )
    }
}
