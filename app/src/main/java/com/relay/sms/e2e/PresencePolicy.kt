/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 67 — last active / presence (Relay-to-Relay, data SMS):
 * the timing policy, as pure logic (no Android APIs, no radio)
 * so the frame budget, the active window and the last-seen
 * buckets are unit-testable on the JVM.
 *
 * The frame budget — why presence cannot spam SMS: a VIEWING
 * frame goes out ONCE, when the user opens a thread with an
 * ENCRYPTED (Relay) peer, and a heartbeat re-sends it every
 * [HEARTBEAT_MS] while the thread stays open — one data SMS per
 * 20 s of viewing — and a STOP goes out once, when the thread is
 * left. An hour of staring at one thread costs at most ~181 data
 * SMS (1 start + 179 heartbeats + 1 stop) — and a data SMS is
 * invisible and never stored, so the peer's phone shows nothing
 * for any of them.
 *
 * The receiver counts the peer as "Active now" for
 * [ACTIVE_WINDOW_MS] after the last VIEWING it saw (see
 * [isActive]): the heartbeat interval is under half the window,
 * so a live viewer always refreshes before the clock runs out,
 * and a peer whose app died mid-view is "Last seen" within 45 s.
 * The last-seen timestamp itself never expires — the header
 * keeps showing "Last seen X ago" from it until a newer signal
 * arrives — so [isActive] and the buckets below are separate
 * questions: active is a window, last-seen is a bucket.
 */
object PresencePolicy {

    /** Re-send VIEWING while the thread stays open, at most this often. */
    const val HEARTBEAT_MS: Long = 20_000L

    /** A peer counts as "Active now" this long after its last VIEWING. */
    const val ACTIVE_WINDOW_MS: Long = 45_000L

    /**
     * Round 73 — how long a boot answer counts as a boot
     * answer: a STOP arriving within this window after OUR
     * boot request to that peer is treated as the answer to
     * that request, not as a live "stopped viewing" — so the
     * hub must not stamp the arrival time as last-seen (see
     * [PresenceManager.isBootAnswer]). Ten minutes: a boot
     * answer is normally seconds away, and a live STOP landing
     * inside the window is the rare, bounded misfire (the next
     * VIEWING re-stamps correctly, and the window is short
     * enough that the staleness is invisible in the header).
     */
    const val BOOT_ANSWER_WINDOW_MS: Long = 10 * 60_000L

    /**
     * Whether a heartbeat is due: still viewing, and the last
     * VIEWING went out at least [HEARTBEAT_MS] ago.
     */
    fun heartbeatDue(lastSentAtMs: Long, nowMs: Long): Boolean =
        nowMs - lastSentAtMs >= HEARTBEAT_MS

    /**
     * No-response backoff (2026-12-12): presence has no ack, so a
     * peer whose Relay is off (or who switched default SMS app)
     * never answers — heartbeating every 20 s into that void is
     * exactly the ping stream that surfaced in the other SMS app.
     * The interval therefore grows with the viewing episode's
     * age: 20 s for the first two minutes (a live peer shows
     * "Active now" promptly), then a minute, then five minutes
     * for a long stare. A fresh episode (thread reopened) starts
     * fast again; the receiver's 45 s window simply expires
     * between the slow beats, which is honest — nothing proved
     * the peer is still there.
     */
    fun heartbeatIntervalMs(episodeAgeMs: Long): Long = when {
        episodeAgeMs < 2 * 60_000L -> HEARTBEAT_MS
        episodeAgeMs < 10 * 60_000L -> 60_000L
        else -> 5 * 60_000L
    }

    /** Whether a heartbeat is due under the no-response backoff. */
    fun heartbeatDue(
        lastSentAtMs: Long,
        episodeStartedAtMs: Long,
        nowMs: Long,
    ): Boolean =
        nowMs - lastSentAtMs >= heartbeatIntervalMs(nowMs - episodeStartedAtMs)

    /**
     * Coalescing window for VIEWING starts (2026-12-12): thread
     * open/close flapping (back-stack returns, list↔thread
     * browsing) must not emit a VIEWING per flap. A VIEWING to
     * the same peer inside this window, with no STOP between,
     * is a duplicate of a signal the peer already holds.
     *
     * Deliberately BELOW [HEARTBEAT_MS] (2026-12-15): at the
     * old 45 s the 20 s heartbeats were coalesced away and
     * real sends landed 60 s apart against the receiver's
     * 45 s active window, so a live viewer lapsed to
     * "last seen" between beats — and one carrier-dropped
     * packet silenced presence for a full minute because the
     * retries were the coalesced heartbeats.
     */
    const val VIEWING_COALESCE_MS: Long = 15_000L

    /**
     * Gate-restart (2026-12-14): whether a settings snapshot
     * should (re)start presence for an already-open thread.
     * Only the gated -> allowed transition counts — flipping
     * Carrier-safe off (directly, or by turning HD & Relay
     * signals back on) or the presence toggle on while the
     * thread is visible. A null [previousAllowed] is the
     * first snapshot: the visibility/conversation triggers
     * own the initial start, so a pre-hydration default
     * snapshot never starts presence on its own.
     */
    fun shouldRestartOnGateOpen(
        previousAllowed: Boolean?,
        allowed: Boolean,
        threadVisible: Boolean,
    ): Boolean = previousAllowed == false && allowed && threadVisible

    /** Gate-restart: the reverse flip stops the signal at once. */
    fun shouldStopOnGateClose(
        previousAllowed: Boolean?,
        allowed: Boolean,
    ): Boolean = previousAllowed == true && !allowed

    /**
     * Gate-restart: how long to wait before retrying a
     * refused VIEWING, or null for no retry. A running
     * carrier cooldown retries at its end (plus slack) —
     * it is the one gate with no observer to restart us.
     * A transient send failure ([canSend] still true)
     * retries after [retryMs]. Every other closed gate
     * (toggle, Carrier-safe, session, blocked/Vault) has
     * its own restart trigger, so no timer is armed.
     */
    fun retryDelayMs(
        nowMs: Long,
        cooldownUntilMs: Long,
        canSend: Boolean,
        retryMs: Long,
        slackMs: Long,
    ): Long? = when {
        cooldownUntilMs > nowMs -> cooldownUntilMs - nowMs + slackMs
        canSend -> retryMs
        else -> null
    }

    /** Whether the peer counts as active from a signal last seen at [lastSeenMs]. */
    fun isActive(lastSeenMs: Long, nowMs: Long): Boolean =
        nowMs - lastSeenMs <= ACTIVE_WINDOW_MS

    /**
     * A last-seen bucket, Telegram-style: the header shows "Last
     * seen just now" under a minute, then the minutes, "an hour
     * ago" for the second hour, the hours, "yesterday" for the
     * second day, the days up to a week, and "a long time ago"
     * past that. A negative age (clock skew) reads as just now.
     */
    sealed interface LastSeenBucket {
        /** Under a minute since the last signal. */
        data object JustNow : LastSeenBucket

        /** 1–59 minutes since the last signal. */
        data class Minutes(val minutes: Long) : LastSeenBucket

        /** The second hour (60–119 minutes) since the last signal. */
        data object AnHour : LastSeenBucket

        /** 2–23 hours since the last signal. */
        data class Hours(val hours: Long) : LastSeenBucket

        /** The second day (24–47 hours) since the last signal. */
        data object Yesterday : LastSeenBucket

        /** 2–6 days since the last signal. */
        data class Days(val days: Long) : LastSeenBucket

        /** A week or more since the last signal. */
        data object LongAgo : LastSeenBucket
    }

    /** The last-seen bucket for a signal last seen at [lastSeenMs]. */
    fun lastSeenBucket(lastSeenMs: Long, nowMs: Long): LastSeenBucket {
        val ageMs = nowMs - lastSeenMs
        val minuteMs = 60_000L
        val hourMs = 3_600_000L
        val dayMs = 86_400_000L
        return when {
            ageMs < minuteMs -> LastSeenBucket.JustNow
            ageMs < hourMs -> LastSeenBucket.Minutes(ageMs / minuteMs)
            ageMs < 2 * hourMs -> LastSeenBucket.AnHour
            ageMs < dayMs -> LastSeenBucket.Hours(ageMs / hourMs)
            ageMs < 2 * dayMs -> LastSeenBucket.Yesterday
            ageMs < 7 * dayMs -> LastSeenBucket.Days(ageMs / dayMs)
            else -> LastSeenBucket.LongAgo
        }
    }
}
