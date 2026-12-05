/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.model.GroupName
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Round 71 — group name sync (Relay-to-Relay, data SMS): the
 * "this group is now called X" packet. One variable-length
 * frame on the handshake port: the 6-byte `RLYH` header with a
 * new type byte (`0x0B`), the 16-byte group id (the same id
 * group typing carries, [E2eGroupWireFormat.deriveGroupIdHex]),
 * an 8-byte big-endian epoch-millis timestamp (the
 * last-writer-wins ordering key), one name-length byte, and the
 * name as UTF-8 bytes:
 *
 *     [RLYH:4][version:1][type:1=0x0B][group id:16][updated at:8][name len:1][name UTF-8]
 *
 * Type `0x0B` is the next free type in the shared `RLYH`
 * data-SMS space (`0x01` probe, `0x02` bundle, `0x03`
 * capability, `0x04` typing, `0x05` group typing, `0x06`
 * presence, `0x07` 1:1 read receipt, `0x08` group read
 * receipt, `0x09` boot status request, `0x0A` group boot
 * status request). The name is EMPTY (length 0) when the group
 * was un-named — clearing a name is a real update, not the
 * absence of one, so it carries its own timestamp and wins
 * like any other rename.
 *
 * The frame is at most [MAX_PACKET_BYTES] bytes — one data-SMS
 * segment — so the name carries at most [MAX_NAME_BYTES] UTF-8
 * bytes ([GroupName.MAX_UTF8_BYTES]: the normalization caps
 * the bytes, so a stored name always fits; [encode] truncates
 * defensively anyway, on a character boundary). Data SMS only,
 * never `RLYH:` text, for the same reason as typing and
 * presence: a variable-length text packet would fall through
 * an old build's handshake gate (which only swallows 70- and
 * 102-byte texts) and surface as a visible gibberish bubble.
 * An old build drops the unknown `0x0B` type silently on the
 * data-SMS path (its [E2eHandshake.decode] returns null) — the
 * group keeps its local name there until that member updates.
 *
 * No encryption, no toggle, no group-encryption gate: the name
 * syncs for plain SMS/MMS groups too, and anyone can rename —
 * the sender's address is the carrier-verified data-SMS
 * origin, the same trust model as typing, presence, and the
 * read receipts, and the group id is unguessable without the
 * full member list. A rename from a blocked sender is dropped
 * by the handler, like every other handshake packet.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object GroupNamePacket {

    /** The group-name packet type byte. */
    const val TYPE_GROUP_NAME: Byte = 0x0B

    /**
     * Largest group-name packet [decode] accepts (legacy
     * 140; [encode] stays within one port-addressed
     * data-SMS segment — 133 usable bytes after the port
     * UDH, so a longer name truncates to fit the wire).
     */
    const val MAX_PACKET_BYTES: Int = 140

    /** Largest name payload [encode] sends, in UTF-8 bytes (133 - 31 header). */
    const val MAX_NAME_BYTES: Int = 102

    /** Smallest group-name packet: header + group id + timestamp + empty name. */
    const val MIN_PACKET_BYTES: Int = 31

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val NAME_LENGTH_OFFSET: Int = HEADER_SIZE + GROUP_ID_BYTES + Long.SIZE_BYTES
    private const val VERSION: Byte = 0x01

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group-name update: which group, when, and its new name (null = un-named). */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** The sender's wall-clock time for this rename (epoch ms) — the LWW ordering key. */
        val updatedAtMs: Long,
        /** The new name, or null when the group was un-named. */
        val name: String?,
    )

    /**
     * Encode a group-name packet: the header, the 16-byte group
     * id, the timestamp big-endian, the name length, and the
     * name as UTF-8. The group id must be well-formed
     * ([E2eGroupWireFormat.isValidGroupIdHex]); anything else is
     * a caller bug, not a packet worth sending. A name longer
     * than [MAX_NAME_BYTES] UTF-8 bytes is truncated on a
     * character boundary (a normalized name never triggers it).
     * Data SMS only, on the handshake port.
     */
    fun encode(groupIdHex: String, name: String?, updatedAtMs: Long): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        val nameBytes = GroupName.truncateUtf8(name.orEmpty(), MAX_NAME_BYTES)
            .toByteArray(StandardCharsets.UTF_8)
        return ByteArray(MIN_PACKET_BYTES + nameBytes.size).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION
            this[5] = TYPE_GROUP_NAME
            groupId.copyInto(this, HEADER_SIZE)
            ByteBuffer.wrap(this, HEADER_SIZE + GROUP_ID_BYTES, Long.SIZE_BYTES).putLong(updatedAtMs)
            this[NAME_LENGTH_OFFSET] = nameBytes.size.toByte()
            nameBytes.copyInto(this, MIN_PACKET_BYTES)
        }
    }

    /**
     * Decode a group-name packet: our magic, version and type,
     * a size within [MIN_PACKET_BYTES]..[MAX_PACKET_BYTES], and
     * a name length that accounts for the rest of the frame
     * exactly. The name must be strict UTF-8 (a decode that does
     * not re-encode byte-identically is malformed, never
     * silently repaired). Returns the group id, the timestamp,
     * and the name (null when empty), or null when these bytes
     * are not a group-name packet (any other packet — including
     * the fixed-size frames — or garbage; the caller falls
     * through to the next decode). Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        // The size check runs first in the `&&` chain (Kotlin
        // short-circuits), so the header reads below never run
        // on a short array. A single `return` (Detekt
        // ReturnCount) — the same shape as the fixed-size
        // decoders, with the name-length check folded into the
        // one boolean.
        val nameLength = bytes.getOrNull(NAME_LENGTH_OFFSET)?.toInt()?.and(0xFF)
        val isGroupName = bytes.size in MIN_PACKET_BYTES..MAX_PACKET_BYTES &&
            nameLength != null &&
            bytes.size == MIN_PACKET_BYTES + nameLength &&
            bytes.copyOfRange(0, 4).contentEquals(MAGIC) &&
            bytes[4] == VERSION &&
            bytes[5] == TYPE_GROUP_NAME
        return if (isGroupName) {
            val nameBytes = bytes.copyOfRange(MIN_PACKET_BYTES, bytes.size)
            decodeUtf8Strict(nameBytes)?.let { name ->
                Decoded(
                    groupIdHex = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex(),
                    updatedAtMs = ByteBuffer.wrap(
                        bytes,
                        HEADER_SIZE + GROUP_ID_BYTES,
                        Long.SIZE_BYTES,
                    ).long,
                    name = name.takeIf { it.isNotEmpty() },
                )
            }
        } else {
            null
        }
    }

    /**
     * Strict UTF-8 decode: Java's decoder replaces malformed
     * sequences with U+FFFD instead of failing, so the round
     * trip is the check — a string that does not re-encode to
     * the same bytes was not valid UTF-8. Null when malformed.
     */
    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoded = String(bytes, StandardCharsets.UTF_8)
        return if (decoded.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) decoded else null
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
