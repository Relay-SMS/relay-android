/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

/**
 * Pure deadline rules for the direct-connection wakelock
 * (Kristin, 2026-12-30). The heartbeat held connections
 * for ~2 minutes at a time with the screen on, but a
 * screen timeout or power-button press still cut them:
 * with no wakelock held, the CPU suspends, the
 * keepalive loop and WebRTC's consent checks freeze,
 * the peer sees silence, and ICE fails. A bounded
 * partial wakelock while a connection is inside its
 * idle window keeps the CPU running with the screen
 * off so the existing heartbeat/ping traffic can flow.
 *
 * The bound is the idle bound: the deadline is set by
 * real activity only (the same events that reset the
 * five-minute idle teardown), never by heartbeat or
 * ping traffic, so two idle phones cannot keep each
 * other's CPUs awake indefinitely. When the deadline
 * passes, the idle teardown closes the connection and
 * the lock is released; the acquire timeout is the
 * backstop if the teardown itself never runs.
 */
object DirectWakeLockPolicy {

    /**
     * Grace past the idle teardown so the lock outlives
     * the teardown job firing: the job needs the CPU to
     * close the connection cleanly.
     */
    const val GRACE_MS: Long = 30_000L

    /**
     * Real activity inside this window of the current
     * deadline does not re-acquire the underlying lock:
     * direct typing is unlimited-cadence, and route()
     * touches idle per packet, so an unthrottled refresh
     * would churn the lock per keystroke. The acquire
     * timeout carries this much slack instead.
     */
    const val REFRESH_THROTTLE_MS: Long = 30_000L

    /** Deadline for a peer whose real activity is now. */
    fun deadlineFor(nowMs: Long): Long =
        nowMs + DirectExtrasPolicy.IDLE_TEARDOWN_MS + GRACE_MS

    /**
     * Whether real activity must re-acquire the
     * underlying lock: no lock held yet, or the new
     * deadline extends past the held timeout by more
     * than the throttle window.
     */
    fun refreshDue(heldDeadlineMs: Long, newDeadlineMs: Long): Boolean =
        heldDeadlineMs <= 0L ||
            newDeadlineMs > heldDeadlineMs + REFRESH_THROTTLE_MS

    /**
     * Acquire timeout for a deadline: until the deadline
     * plus throttle slack, so a throttled refresh can
     * never let the lock lapse before the deadline it
     * covers. Hard-capped at one idle window plus grace
     * plus slack — a single hold can never keep the CPU
     * awake longer than that, whatever the caller does.
     */
    fun acquireTimeoutMs(nowMs: Long, deadlineMs: Long): Long =
        (deadlineMs - nowMs + REFRESH_THROTTLE_MS).coerceIn(
            1L,
            DirectExtrasPolicy.IDLE_TEARDOWN_MS + GRACE_MS +
                REFRESH_THROTTLE_MS,
        )
}

/**
 * Per-peer deadline bookkeeping for the direct
 * wakelock, kept pure so the bound is unit-testable
 * without Android. The Android holder
 * ([DirectWakeLock]) applies the verdicts: a non-null
 * timeout means (re)acquire the underlying lock for
 * that long; a true release means drop it.
 */
class DirectWakeLockState {

    private val deadlinesMs = mutableMapOf<String, Long>()

    // Deadline the current underlying hold covers (the
    // acquire timeout itself runs throttle-slack past
    // it; comparing against the timeout would skew the
    // refresh throttle by that slack).
    private var heldDeadlineMs: Long = 0L

    /**
     * Real activity for [canonical] at [nowMs]: extend
     * its deadline, sweep expired peers, and return the
     * acquire timeout when the underlying lock must be
     * (re)acquired, or null when the current hold
     * already covers the new deadline.
     */
    fun onRealActivity(canonical: String, nowMs: Long): Long? {
        deadlinesMs[canonical] = DirectWakeLockPolicy.deadlineFor(nowMs)
        sweepExpired(nowMs)
        val latest = deadlinesMs.values.maxOrNull() ?: return null
        if (!DirectWakeLockPolicy.refreshDue(heldDeadlineMs, latest)) {
            return null
        }
        val timeout = DirectWakeLockPolicy.acquireTimeoutMs(nowMs, latest)
        heldDeadlineMs = latest
        return timeout
    }

    /**
     * The peer's connection closed. Returns true when
     * no peer remains and the underlying lock must be
     * released now instead of waiting out its timeout.
     */
    fun onPeerClosed(canonical: String): Boolean {
        deadlinesMs.remove(canonical)
        if (deadlinesMs.isNotEmpty()) return false
        heldDeadlineMs = 0L
        return true
    }

    /**
     * Drop peers whose deadline passed (their idle
     * teardown should already have closed them; this
     * is the belt to that suspenders, run from the
     * keepalive loop). Returns true when the last peer
     * expired and the lock must be released.
     */
    fun sweep(nowMs: Long): Boolean {
        val hadPeers = deadlinesMs.isNotEmpty()
        sweepExpired(nowMs)
        if (!hadPeers || deadlinesMs.isNotEmpty()) return false
        heldDeadlineMs = 0L
        return true
    }

    private fun sweepExpired(nowMs: Long) {
        deadlinesMs.entries.removeAll { it.value <= nowMs }
    }
}
