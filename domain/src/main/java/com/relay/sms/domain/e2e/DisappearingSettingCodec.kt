/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * Disappearing-messages setting sync packet (capability
 * flags2 bit 7): one compact plaintext,
 * `[0xC9][timerSeconds varint][changedAtMs varint]`, carried
 * encrypted as payload type `0x14` (1:1, Olm) or `0x15`
 * (group, sender key, fanned out per member). At most
 * 1 + 3 + 6 = 10 bytes, so it fits ONE SMS segment on both
 * paths (a steady-state Olm message pads plaintext to a
 * 16-byte block and still fits; the group envelope overhead
 * leaves the same room).
 *
 * [timerSeconds] is one of [VALID_TIMER_SECONDS] — 0 means
 * disappearing messages are OFF. There is no legacy JSON
 * form: the packet is only ever sent to a peer (or a group
 * whose every member) that declared flags2 bit 7, so an
 * older build never receives a payload type it would turn
 * into an undecryptable placeholder, and its timer simply
 * never syncs.
 *
 * [changedAtMs] is the sender's wall-clock epoch millis of
 * the change; receivers resolve conflicts last-writer-wins
 * on it (see the app-side manager). Strict decode: wrong
 * tag, an out-of-set timer, a non-positive timestamp,
 * truncation, or trailing bytes are all malformed and
 * dropped, never partially applied.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable.
 */
object DisappearingSettingCodec {

    /** The only timer values either side may set, in seconds. 0 = off. */
    val VALID_TIMER_SECONDS: Set<Long> = setOf(
        0L,
        30L,
        60L,
        300L,
        1_800L,
        3_600L,
        21_600L,
        43_200L,
        86_400L,
        604_800L,
        2_419_200L,
    )

    /** One decoded setting change. */
    data class Setting(
        /** Disappearing timer in seconds; 0 = off. Always in [VALID_TIMER_SECONDS]. */
        val timerSeconds: Long,
        /** Sender wall-clock epoch millis of the change (LWW key). */
        val changedAtMs: Long,
    ) {
        /** The timer as the repository stores it: millis, or null when off. */
        val timerMs: Long? get() = if (timerSeconds == 0L) null else timerSeconds * 1_000L
    }

    /** Whether [timerMs] (null = off) is a settable timer value. */
    fun isValidTimerMs(timerMs: Long?): Boolean =
        timerMs == null || (timerMs % 1_000L == 0L && timerMs / 1_000L in VALID_TIMER_SECONDS)

    /** [timerMs] (null = off) as wire seconds; caller validates first. */
    fun timerSecondsOf(timerMs: Long?): Long = if (timerMs == null) 0L else timerMs / 1_000L

    /**
     * Encode one setting change. Throws on an out-of-set
     * timer or a non-positive [changedAtMs] — both are caller
     * bugs, not packets worth sending.
     */
    fun encode(timerSeconds: Long, changedAtMs: Long): ByteArray {
        require(timerSeconds in VALID_TIMER_SECONDS) { "timer $timerSeconds is not a valid value" }
        require(changedAtMs > 0) { "changedAtMs must be positive" }
        return CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_DISAPPEARING)
            .varint(timerSeconds)
            .varint(changedAtMs)
            .build()
    }

    /** Strict decode; null on anything malformed (see the class KDoc). */
    @Suppress("ReturnCount")
    fun decode(bytes: ByteArray): Setting? {
        val reader = CompactBinaryCodec.Reader(bytes)
        if (reader.tag() != CompactBinaryCodec.TAG_DISAPPEARING) return null
        val timerSeconds = reader.varint() ?: return null
        if (timerSeconds !in VALID_TIMER_SECONDS) return null
        val changedAtMs = reader.varint() ?: return null
        if (changedAtMs <= 0) return null
        if (!reader.exhausted()) return null
        return Setting(timerSeconds, changedAtMs)
    }
}
