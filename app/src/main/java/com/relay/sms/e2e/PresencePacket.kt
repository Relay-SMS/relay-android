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
 * Presence state shared by the data-SMS packets and the sync
 * frames: [Away] = not viewing, [ViewingBottom] = viewing at
 * the newest end (new arrivals are actually seen, so they may
 * auto-read), [ViewingScrolled] = viewing but scrolled up
 * (active, but new arrivals are NOT seen and must not read).
 * Wire bytes 0/1/2 and sync names "away"/"bottom"/"scrolled"
 * are the cross-platform contract (desktop matches).
 */
enum class PresenceState(val wireByte: Byte, val wireName: String) {
    Away(0, "away"),
    ViewingBottom(1, "bottom"),
    ViewingScrolled(2, "scrolled"),
    ;

    /** Bottom and scrolled both count as viewing/active. */
    val viewing: Boolean get() = this != Away

    companion object {
        /** Unknown bytes degrade to [Away] (never a false read). */
        fun fromWireByte(byte: Byte): PresenceState =
            entries.firstOrNull { it.wireByte == byte } ?: Away

        /** Sync-frame name; unknown/absent returns null. */
        fun fromWireName(name: String?): PresenceState? =
            entries.firstOrNull { it.wireName == name }

        /** Legacy boolean: viewing meant at the thread (bottom). */
        fun fromViewing(viewing: Boolean): PresenceState =
            if (viewing) ViewingBottom else Away

        /**
         * The state a peer should see when several of our
         * devices view the same thread: any bottom wins, else
         * any scrolled, else away.
         */
        fun effective(states: Iterable<PresenceState>): PresenceState = when {
            states.any { it == ViewingBottom } -> ViewingBottom
            states.any { it == ViewingScrolled } -> ViewingScrolled
            else -> Away
        }
    }
}

/**
 * One presence signal: the [state] plus the honest read claim
 * riding it — [readUpToMs] is the newest readable incoming
 * message the sender had actually seen at the bottom (0 = no
 * claim, e.g. read receipts off) and [e2eMessageId] names that
 * exact message when known. State-change packets carry the
 * claim, so no per-text read SMS is needed: entering at the
 * bottom, returning to the bottom, scrolling up (frozen
 * watermark) and leaving each confirm reads up to the claim.
 */
data class PresenceSignal(
    val state: PresenceState,
    val readUpToMs: Long = 0L,
    val e2eMessageId: String? = null,
) {
    val viewing: Boolean get() = state.viewing

    companion object {
        fun of(
            viewing: Boolean,
            readUpToMs: Long = 0L,
            e2eMessageId: String? = null,
        ): PresenceSignal = PresenceSignal(
            PresenceState.fromViewing(viewing),
            readUpToMs,
            e2eMessageId,
        )
    }
}

/**
 * Presence packet (Relay-to-Relay, data SMS, type `0x06`).
 *
 * V2 (31 bytes): `RLYH`, version 2, type, state byte
 * ([PresenceState]), read-up-to epoch millis int64 BE, and
 * the newest readable message's UUID (16 bytes, all zero when
 * none/unknown). Legacy v1 (7 bytes: header + state byte,
 * 1 = viewing/bottom, 0 = away, no read claim) still decodes.
 * An old build drops the v2 frame silently (unknown version /
 * size on its exact-size decode), so presence degrades to "no
 * status" against a peer that has not updated — the same
 * degradation every new signal type here accepts. Data SMS
 * only, never text (see the typing frame's reasoning).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable.
 */
object PresencePacket {

    /** The presence packet type byte (1:1). */
    const val TYPE_PRESENCE: Byte = 0x06

    /** Legacy v1 size: header + state byte. */
    const val PRESENCE_SIZE: Int = 7

    /** V2 size: header + state + readUpTo int64 + UUID. */
    const val PRESENCE_V2_SIZE: Int = 31

    private const val HEADER_SIZE: Int = 6
    private const val VERSION: Byte = 0x01
    private const val VERSION_V2: Byte = 0x02
    private const val UUID_BYTES: Int = 16

    private val MAGIC: ByteArray = byteArrayOf(0x52, 0x4C, 0x59, 0x48) // "RLYH"

    /** Encode a v2 presence packet (31 bytes). */
    fun encode(signal: PresenceSignal): ByteArray {
        val uuid = signal.e2eMessageId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return ByteArray(PRESENCE_V2_SIZE).apply {
            MAGIC.copyInto(this, 0)
            this[4] = VERSION_V2
            this[5] = TYPE_PRESENCE
            this[HEADER_SIZE] = signal.state.wireByte
            ByteBuffer.wrap(this, HEADER_SIZE + 1, Long.SIZE_BYTES)
                .putLong(signal.readUpToMs.coerceAtLeast(0L))
            if (uuid != null) {
                ByteBuffer.wrap(this, HEADER_SIZE + 1 + Long.SIZE_BYTES, UUID_BYTES)
                    .putLong(uuid.mostSignificantBits)
                    .putLong(uuid.leastSignificantBits)
            }
        }
    }

    /** Legacy-shaped convenience: viewing = bottom, no read claim. */
    fun encode(viewing: Boolean): ByteArray = encode(PresenceSignal.of(viewing))

    /**
     * Decode v1 or v2. Returns null when these bytes are not a
     * presence packet. Never throws on input. A zero UUID (or
     * a v1 frame) yields a null [PresenceSignal.e2eMessageId];
     * v1 yields readUpTo 0 (no claim).
     */
    fun decodeSignal(bytes: ByteArray): PresenceSignal? {
        if (bytes.size < PRESENCE_SIZE) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        if (bytes[5] != TYPE_PRESENCE) return null
        return when {
            bytes.size == PRESENCE_SIZE && bytes[4] == VERSION -> PresenceSignal(
                // Legacy leniency: only 0x01 meant viewing.
                if (bytes[HEADER_SIZE].toInt() == 0x01) {
                    PresenceState.ViewingBottom
                } else {
                    PresenceState.Away
                },
            )
            bytes.size == PRESENCE_V2_SIZE && bytes[4] == VERSION_V2 -> {
                val readUpToMs = ByteBuffer
                    .wrap(bytes, HEADER_SIZE + 1, Long.SIZE_BYTES).long
                val buffer = ByteBuffer
                    .wrap(bytes, HEADER_SIZE + 1 + Long.SIZE_BYTES, UUID_BYTES)
                val uuid = UUID(buffer.long, buffer.long)
                PresenceSignal(
                    state = PresenceState.fromWireByte(bytes[HEADER_SIZE]),
                    readUpToMs = readUpToMs.coerceAtLeast(0L),
                    e2eMessageId = uuid.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
                        ?.toString(),
                )
            }
            else -> null
        }
    }

    /** Viewing-only decode (bottom/scrolled true), or null. */
    fun decode(bytes: ByteArray): Boolean? = decodeSignal(bytes)?.viewing
}
