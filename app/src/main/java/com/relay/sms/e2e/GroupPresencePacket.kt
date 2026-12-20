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
 * Group presence packet (Relay-to-Relay, data SMS, type
 * `0x0C`): the group variant of [PresencePacket]. The sender's
 * address says WHO, the 16-byte group id says WHICH group.
 *
 * V2 (47 bytes): `RLYH`, version 2, type, group id 16, state
 * byte ([PresenceState]), read-up-to int64 BE, newest
 * readable UUID 16 (zero when none). Legacy v1 (23 bytes:
 * header + group id + state, 1 = bottom, 0 = away, no read
 * claim) still decodes. Data SMS only, never text.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable.
 */
object GroupPresencePacket {

    /** The group presence packet type byte. */
    const val TYPE_GROUP_PRESENCE: Byte = 0x0C

    /** Legacy v1 size: header + group id + state. */
    const val GROUP_PRESENCE_SIZE: Int = 23

    /** V2 size: header + group id + state + readUpTo + UUID. */
    const val GROUP_PRESENCE_V2_SIZE: Int = 47

    private const val HEADER_SIZE: Int = 6
    private const val GROUP_ID_BYTES: Int = 16
    private const val VERSION: Byte = 0x01
    private const val VERSION_V2: Byte = 0x02
    private const val UUID_BYTES: Int = 16

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** A decoded group presence packet. */
    data class Decoded(
        /** The group id, 32 lowercase hex chars (16 bytes). */
        val groupIdHex: String,
        /** The sender's presence state + read claim. */
        val signal: PresenceSignal,
    ) {
        /** True while viewing (bottom or scrolled). */
        val viewing: Boolean get() = signal.viewing
        val state: PresenceState get() = signal.state
        val readUpToMs: Long get() = signal.readUpToMs
        val e2eMessageId: String? get() = signal.e2eMessageId
    }

    /** Encode a v2 group presence packet (47 bytes). */
    fun encode(groupIdHex: String, signal: PresenceSignal): ByteArray {
        require(E2eGroupWireFormat.isValidGroupIdHex(groupIdHex)) {
            "group id must be 32 lowercase hex chars"
        }
        val groupId = groupIdHex.hexToBytes() ?: error("group id must be 32 lowercase hex chars")
        val uuid = signal.e2eMessageId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return ByteArray(GROUP_PRESENCE_V2_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION_V2
            this[5] = TYPE_GROUP_PRESENCE
            groupId.copyInto(this, HEADER_SIZE)
            val stateAt = HEADER_SIZE + GROUP_ID_BYTES
            this[stateAt] = signal.state.wireByte
            ByteBuffer.wrap(this, stateAt + 1, Long.SIZE_BYTES)
                .putLong(signal.readUpToMs.coerceAtLeast(0L))
            if (uuid != null) {
                ByteBuffer.wrap(this, stateAt + 1 + Long.SIZE_BYTES, UUID_BYTES)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
            }
        }
    }

    /** Legacy-shaped convenience: viewing = bottom, no read claim. */
    fun encode(groupIdHex: String, viewing: Boolean): ByteArray =
        encode(groupIdHex, PresenceSignal.of(viewing))

    /**
     * Decode v1 or v2; null when not a group presence packet.
     * Never throws on input.
     */
    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < GROUP_PRESENCE_SIZE) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        if (bytes[5] != TYPE_GROUP_PRESENCE) return null
        val groupIdHex = bytes
            .copyOfRange(HEADER_SIZE, HEADER_SIZE + GROUP_ID_BYTES).toHex()
        val stateAt = HEADER_SIZE + GROUP_ID_BYTES
        return when {
            bytes.size == GROUP_PRESENCE_SIZE && bytes[4] == VERSION -> Decoded(
                groupIdHex,
                PresenceSignal(
                    if (bytes[stateAt].toInt() == 0x01) {
                        PresenceState.ViewingBottom
                    } else {
                        PresenceState.Away
                    },
                ),
            )
            bytes.size == GROUP_PRESENCE_V2_SIZE && bytes[4] == VERSION_V2 -> {
                val readUpToMs = ByteBuffer
                    .wrap(bytes, stateAt + 1, Long.SIZE_BYTES).long
                val buffer = ByteBuffer
                    .wrap(bytes, stateAt + 1 + Long.SIZE_BYTES, UUID_BYTES)
                val uuid = UUID(buffer.long, buffer.long)
                Decoded(
                    groupIdHex,
                    PresenceSignal(
                        state = PresenceState.fromWireByte(bytes[stateAt]),
                        readUpToMs = readUpToMs.coerceAtLeast(0L),
                        e2eMessageId = uuid
                            .takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
                            ?.toString(),
                    ),
                )
            }
            else -> null
        }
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
