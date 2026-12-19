/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Round 74 — profile sync (Relay-to-Relay, data SMS): the "this
 * is my display name" packet. One variable-length frame on the
 * handshake port: the 6-byte `RLYH` header with a new type byte
 * (`0x0F`), an 8-byte big-endian epoch-millis timestamp (the
 * last-writer-wins ordering key), the 8-byte avatar hash (the
 * first 8 bytes of the SHA-256 of the sender's avatar
 * thumbnail, all zeroes when the sender has no avatar), one
 * name-length byte, and the display name as UTF-8 bytes:
 *
 *     [RLYH:4][version:1][type:1=0x0F][updated at:8][avatar hash:8][name len:1][name UTF-8]
 *
 * The name-length byte's high bit is the deliberate-clear
 * flag: set only when the sender explicitly cleared BOTH
 * name and avatar (empty profile, real edit stamp). An
 * empty packet WITHOUT the flag is absence, not a clear —
 * older builds minted now-stamped empty packets from a
 * lost/unreadable profile store, which won last-writer-wins,
 * cleared the receiver's held profile, and drew an ack every
 * establishment (Kristin 2026-12-18). Receivers ignore an
 * unflagged empty packet entirely: no apply, no ack. The
 * name is at most 109 bytes, so the high bit was free; an
 * older build reads the flagged length as a size mismatch
 * and drops a deliberate clear silently until it updates.
 *
 * Type `0x0F` is the next free type in the shared `RLYH`
 * data-SMS space (`0x01` probe, `0x02` bundle, `0x03`
 * capability, `0x04` typing, `0x05` group typing, `0x06`
 * presence, `0x07` 1:1 read receipt, `0x08` group read
 * receipt, `0x09` boot status request, `0x0A` group boot
 * status request, `0x0B` group name, `0x0C` group presence,
 * `0x0D` last viewed, `0x0E` group last viewed). The name is
 * EMPTY (length 0) when the sender cleared their display name
 * — clearing is a real update, not the absence of one, so it
 * carries its own timestamp and wins like any other change.
 *
 * The frame is at most [MAX_PACKET_BYTES] bytes — one data-SMS
 * segment — so the name carries at most [MAX_NAME_BYTES] UTF-8
 * bytes ([encode] truncates defensively on a character
 * boundary; a stored name is already capped by
 * [ProfileAvatarCodec.MAX_DISPLAY_NAME_CHARS]).
 *
 * The AVATAR IMAGE does not ride this packet: even a 96 px
 * thumbnail is kilobytes, and a data-SMS segment carries 133 bytes
 * — the image rides the chunked companion packet, type `0x10`
 * (see [ProfileAvatarChunkPacket]), one segment per chunk, and
 * only to peers that are ENCRYPTED. This packet carries the
 * hash so the receiver knows, before any chunk arrives,
 * whether the thumbnail it already holds is current: when
 * the chunks reassemble, the receiver stores them only when
 * their hash differs from the stored record — a re-sent
 * thumbnail the receiver already holds is dropped, not
 * re-written. The sender sends the chunks on every profile
 * change and on an explicit profile request whose stamp/hash
 * mismatches (never on a plain boot answer — a lost chunk
 * set is repaired by the receiver's profile/chunk request,
 * and a receiver that
 * missed the chunks still shows the pushed NAME from this
 * packet).
 *
 * Data SMS only, never `RLYH:` text, for the same reason as
 * typing and presence: a variable-length text packet would
 * fall through an old build's handshake gate (which only
 * swallows 70- and 102-byte texts) and surface as a visible
 * gibberish bubble. An old build drops the unknown `0x0F`
 * type silently on the data-SMS path (its
 * [E2eHandshake.decode] returns null) — the peer keeps
 * showing the number there until it updates.
 *
 * Gate: ENCRYPTED peers only (see [ProfileSender]) — unlike
 * the group name, a profile is personal data, and a peer
 * that has not proven to run Relay (no session) gets
 * nothing. The sender's address is the carrier-verified
 * data-SMS origin, the same trust model as typing, presence,
 * and the read receipts. A profile from a blocked sender is
 * dropped by the handler, like every other handshake packet.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object ProfilePacket {

    /** The profile packet type byte. */
    const val TYPE_PROFILE: Byte = 0x0F

    /**
     * Largest profile packet [decode] accepts (legacy 140;
     * [encode] stays within one port-addressed data-SMS
     * segment — 133 usable bytes after the port UDH).
     */
    const val MAX_PACKET_BYTES: Int = 133

    /** Largest name payload, in UTF-8 bytes (133 - 24 header). */
    const val MAX_NAME_BYTES: Int = 109

    /** Smallest profile packet: header + timestamp + hash + empty name. */
    const val MIN_PACKET_BYTES: Int = 24

    /** The avatar hash, in bytes (first 8 bytes of the thumbnail's SHA-256). */
    const val AVATAR_HASH_BYTES: Int = 8

    private const val HEADER_SIZE: Int = 6
    private const val UPDATED_AT_OFFSET: Int = HEADER_SIZE
    private const val AVATAR_HASH_OFFSET: Int = HEADER_SIZE + Long.SIZE_BYTES
    private const val NAME_LENGTH_OFFSET: Int = AVATAR_HASH_OFFSET + AVATAR_HASH_BYTES
    private const val VERSION: Byte = 0x01

    /** Deliberate-clear flag: high bit of the name-length byte. */
    private const val CLEAR_FLAG: Int = 0x80

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded profile update: the sender's display name, when, and their avatar hash. */
    data class Decoded(
        /** The display name, or null when the sender cleared it. */
        val displayName: String?,
        /** The sender's wall-clock time for this profile (epoch ms) — the LWW key. */
        val updatedAtMs: Long,
        /**
         * First 8 bytes of the SHA-256 of the sender's avatar
         * thumbnail, as 16 lowercase hex chars — or null when
         * the sender has no avatar.
         */
        val avatarHashHex: String?,
        /**
         * True only for an explicit clear of both name and
         * avatar. An empty packet without it is absence (a
         * lost/unreadable sender profile), never a clear —
         * receivers ignore it. See the class KDoc.
         */
        val deliberateClear: Boolean = false,
    )

    /**
     * Encode a profile packet: the header, the timestamp
     * big-endian, the avatar hash (all zeroes when
     * [avatarHashHex] is null), the name length, and the name
     * as UTF-8. The hash must be 16 lowercase hex chars (or
     * null); anything else is a caller bug, not a packet worth
     * sending. A name longer than [MAX_NAME_BYTES] UTF-8 bytes
     * is truncated on a character boundary. Data SMS only, on
     * the handshake port.
     */
    fun encode(displayName: String?, updatedAtMs: Long, avatarHashHex: String?): ByteArray {
        val hashBytes = avatarHashHex?.let {
            require(it.length == AVATAR_HASH_BYTES * 2 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }) {
                "avatar hash must be 16 lowercase hex chars"
            }
            it.hexToBytes() ?: error("avatar hash must be 16 lowercase hex chars")
        } ?: ByteArray(AVATAR_HASH_BYTES)
        val nameBytes = truncateUtf8(displayName.orEmpty(), MAX_NAME_BYTES)
            .toByteArray(StandardCharsets.UTF_8)
        // Deliberate clear: empty name, no avatar, real edit
        // stamp. An empty profile at stamp 0 is absent and
        // never sends (ProfileSender); if one is encoded
        // anyway it carries no flag and receivers ignore it.
        val deliberateClear = nameBytes.isEmpty() &&
            avatarHashHex == null && updatedAtMs > 0L
        return ByteArray(MIN_PACKET_BYTES + nameBytes.size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_PROFILE
            ByteBuffer.wrap(this, UPDATED_AT_OFFSET, Long.SIZE_BYTES).putLong(updatedAtMs)
            hashBytes.copyInto(this, AVATAR_HASH_OFFSET)
            this[NAME_LENGTH_OFFSET] = (
                nameBytes.size or if (deliberateClear) CLEAR_FLAG else 0
                ).toByte()
            nameBytes.copyInto(this, MIN_PACKET_BYTES)
        }
    }

    /**
     * Decode a profile packet: our magic, version and type, a
     * size within [MIN_PACKET_BYTES]..[MAX_PACKET_BYTES], and a
     * name length that accounts for the rest of the frame
     * exactly. The name must be strict UTF-8 (a decode that
     * does not re-encode byte-identically is malformed, never
     * silently repaired). An all-zero hash decodes as null
     * (no avatar). Returns the name, timestamp, and hash, or
     * null when these bytes are not a profile packet (any other
     * packet — including the fixed-size frames — or garbage;
     * the caller falls through to the next decode). Never
     * throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val lengthByte = bytes.getOrNull(NAME_LENGTH_OFFSET)?.toInt()?.and(0xFF) ?: 0
        val nameLength = lengthByte.and(CLEAR_FLAG.inv() and 0xFF)
        val isProfile = bytes.size in MIN_PACKET_BYTES..MAX_PACKET_BYTES &&
            bytes.size == MIN_PACKET_BYTES + nameLength &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_PROFILE
        return if (isProfile) {
            val nameBytes = bytes.copyOfRange(MIN_PACKET_BYTES, bytes.size)
            decodeUtf8Strict(nameBytes)?.let { name ->
                val hashBytes = bytes.copyOfRange(AVATAR_HASH_OFFSET, AVATAR_HASH_OFFSET + AVATAR_HASH_BYTES)
                val avatarHashHex =
                    hashBytes.toHex().takeIf { it != "0000000000000000" }
                Decoded(
                    displayName = name.takeIf { it.isNotEmpty() },
                    updatedAtMs = ByteBuffer.wrap(bytes, UPDATED_AT_OFFSET, Long.SIZE_BYTES).long,
                    avatarHashHex = avatarHashHex,
                    // The flag only means a clear on a fully
                    // empty packet; anywhere else it is noise
                    // from a malformed frame, never a clear.
                    deliberateClear = lengthByte and CLEAR_FLAG != 0 &&
                        name.isEmpty() && avatarHashHex == null,
                )
            }
        } else {
            null
        }
    }

    /** Truncate [text] to at most [maxBytes] UTF-8 bytes, on a character boundary. */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var end = maxBytes
        // Back off over UTF-8 continuation bytes (10xxxxxx) so
        // the cut never splits a multi-byte character.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, StandardCharsets.UTF_8)
    }

    /** Strict UTF-8 decode: a string that does not re-encode to the same bytes was not valid UTF-8. */
    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoded = String(bytes, StandardCharsets.UTF_8)
        return if (decoded.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) decoded else null
    }

    /** Bytes as lowercase hex, no separator. */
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
