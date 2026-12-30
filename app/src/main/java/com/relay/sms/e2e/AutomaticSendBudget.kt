/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Global budget for deferrable automatic SMS (2026-12-29
 * carrier audit): per-peer cooldowns all come due at once
 * after an update, a reboot, or a profile edit, and the
 * fan-out loops (boot requests, capability re-declares,
 * profile announces, probe sweeps) could emit dozens of
 * near-identical automatic segments across peers within
 * minutes — a broadcast signature carrier filters flag by
 * shape and rate, not by monthly volume. A light user who
 * barely texts was carrier-blocked with 51 automatic
 * segments in the cycle.
 *
 * Deferrable kinds (probe, fallback probe, capability,
 * boot/group-boot status, profile packet, group name) draw
 * from one persisted token bucket at the
 * [E2eDataSmsSender] choke point: burst [BURST], refill one
 * token per [REFILL_MS]. When empty the send is dropped,
 * not delayed — every deferrable path tolerates a lost
 * packet and re-fires on a later trigger, and dropping
 * never holds a receiver or a mutex. Interactive kinds
 * (presence, typing, read, bundle) and already-paced
 * control fragments (media keys, sender keys, direct
 * setup, mutations) are exempt: their own bounds apply
 * and a dropped STOP or answer would do real harm.
 *
 * Persisted through [AutomaticSignalClock] so a process
 * restart or app update does not reset the bucket — the
 * in-memory reset is exactly what made post-update bursts
 * possible. Tokens are stored in thousandths in the entry
 * stamp; the entry time is the last refill instant.
 */
object AutomaticSendBudget {

    /** Burst allowance: one thread-open cascade fits. */
    const val BURST: Long = 6L

    /** One token back per interval: ~36/hour sustained. */
    const val REFILL_MS: Long = 10_000L

    private val lock = Any()
    private const val KEY = "automatic-send-budget"
    private const val SCALE = 1_000L

    /** True when [kind] draws from the deferrable budget. */
    fun isDeferrable(kind: DataSmsKind): Boolean = when (kind) {
        DataSmsKind.PROBE,
        DataSmsKind.AUTO_FALLBACK,
        DataSmsKind.CAPABILITY,
        DataSmsKind.BOOT_STATUS_REQUEST,
        DataSmsKind.GROUP_BOOT_STATUS_REQUEST,
        DataSmsKind.PROFILE,
        DataSmsKind.GROUP_NAME -> true
        else -> false
    }

    /**
     * Pure bucket step: given stored [tokensMilli] at
     * [storedAtMs], returns (allowed, newTokensMilli) at
     * [nowMs]. A first-ever or long-idle bucket is full.
     */
    fun step(
        tokensMilli: Long?,
        storedAtMs: Long,
        nowMs: Long,
    ): Pair<Boolean, Long> {
        val cap = BURST * SCALE
        val refilled = if (tokensMilli == null) {
            cap
        } else {
            val elapsed = (nowMs - storedAtMs).coerceAtLeast(0L)
            minOf(cap, tokensMilli + elapsed * SCALE / REFILL_MS)
        }
        return if (refilled >= SCALE) {
            true to (refilled - SCALE)
        } else {
            false to refilled
        }
    }

    /**
     * Draws one token for [kind] when deferrable; true when
     * the send may go out. Non-deferrable kinds always pass
     * and never touch the bucket. A null [clock] (hand-built
     * tests) passes everything.
     */
    fun tryAcquire(
        clock: AutomaticSignalClock?,
        kind: DataSmsKind,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!isDeferrable(kind) || clock == null) return true
        // Serialized: fan-out loops run on several threads
        // and must not each read the same full bucket.
        return synchronized(lock) {
            val entry = clock.get(KEY)
            val (allowed, tokens) =
                step(entry?.stamp, entry?.atMs ?: nowMs, nowMs)
            clock.put(
                KEY,
                AutomaticSignalClock.Entry(atMs = nowMs, stamp = tokens),
            )
            allowed
        }
    }
}
