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
 * No-heartbeat presence over SMS (Kristin, 2026-12-16): a
 * VIEWING frame goes out ONCE when the user opens a thread
 * with an ENCRYPTED (Relay) peer, and a STOP goes out ONCE
 * when the thread is left (navigate away, screen off, other
 * app). No periodic beats over SMS — diagnostics showed
 * heartbeat presence alone could run up hundreds of
 * automatic segments. Real activity (sending a message)
 * refreshes VIEWING, coalesced to one per
 * [VIEWING_COALESCE_MS]. The one exception (Kristin,
 * 2026-12-29): while a direct (WebRTC) channel is already
 * connected, the viewing packet re-sends over it every
 * ~10s — no SMS spend, and it may keep the direct path
 * alive. That loop lives in the direct manager, never
 * falls back to SMS, and stops with the channel.
 *
 * The receiver counts the peer as "Active now" for
 * [ACTIVE_WINDOW_MS] (10 minutes) after the last VIEWING it
 * saw (see [isActive]): a lost STOP (crash, screen off without
 * a clean exit, carrier drop) therefore expires bounded, and
 * a silent stare longer than the window ages to "Last seen"
 * until the next real activity.
 * The last-seen timestamp itself never expires — the header
 * keeps showing "Last seen X ago" from it until a newer signal
 * arrives — so [isActive] and the buckets below are separate
 * questions: active is a window, last-seen is a bucket.
 */
object PresencePolicy {

    /** Re-send VIEWING while the thread stays open, at most this often. */
    const val HEARTBEAT_MS: Long = 20_000L

    /** A peer counts as "Active now" this long after its last VIEWING. */
    const val ACTIVE_WINDOW_MS: Long = 10 * 60_000L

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
     * age: 20 s for the first minute (a live peer shows
     * "Active now" promptly), then a minute, then five minutes
     * for a long stare. The fast phase was two minutes until
     * 2026-12-16, when a ~2-minute check between Diagnostics
     * screenshots showed +33 automatic segments with three
     * devices viewing: every device's episode paid the 20 s
     * cadence for its whole first two minutes, and navigating
     * away and back restarted it. One minute keeps the prompt
     * "Active now" and halves that. A fresh episode (thread
     * reopened) starts fast again; the receiver's 45 s window
     * simply expires between the slow beats, which is honest —
     * nothing proved the peer is still there.
     */
    fun heartbeatIntervalMs(episodeAgeMs: Long): Long = when {
        episodeAgeMs < 60_000L -> HEARTBEAT_MS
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
    const val VIEWING_COALESCE_MS: Long = 5 * 60_000L

    /**
     * Coalescing window for a LINKED device's VIEWING
     * (2026-12-16): phone, desktop and tablet each heartbeat
     * the same viewing through the hub, and at the 15 s
     * window every device's 20 s beat went out — three
     * segments per beat per peer for one person looking at
     * one thread. A linked-origin VIEWING is therefore
     * dropped while any VIEWING to the same key was accepted
     * inside this window: with the phone viewing too, the
     * linked beats collapse into the phone's stream and cost
     * nothing; desktop/tablet-only viewing still refreshes
     * every ~40 s, inside the receiver's 45 s active window.
     * The phone's own VIEWING keeps [VIEWING_COALESCE_MS],
     * and a STOP from anywhere always sends and clears.
     */
    const val LINKED_VIEWING_COALESCE_MS: Long = 5 * 60_000L

    /**
     * Episode flap grace (2026-12-16): leaving the thread
     * (e.g. to check Diagnostics) used to STOP at once, and
     * returning started a NEW episode — a fresh VIEWING plus
     * the fast-phase beats again, every flap, on every
     * device. The STOP is now held this long: a return
     * inside the grace cancels it and keeps the existing
     * episode and heartbeat cadence, so a quick look away
     * costs nothing extra; no return, and the STOP goes out
     * once, this long after leaving. The receiver's 45 s
     * active window covers the gap either way.
     */
    const val STOP_GRACE_MS: Long = 30_000L

    /** Direct WebRTC presence: no flap grace, only duplicate guard. */
    const val DIRECT_COALESCE_MS: Long = 1_000L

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

    /**
     * Bottom leeway (Kristin 2026-12-19): "at the bottom" for
     * presence/read purposes persists while the reader is at
     * most this many viewport heights scrolled up. A quick
     * scroll up to re-read the last screenfuls still sees new
     * arrivals land (and auto-reads them); only beyond two
     * screens does the state become scrolled.
     */
    const val BOTTOM_LEEWAY_SCREENS: Float = 2f

    /**
     * Bottom<->scrolled transitions debounce this long: a
     * quick scroll up and back inside it sends nothing at
     * all. Entering (away->viewing) and leaving are NOT
     * debounced by this — the flap grace covers leaving.
     */
    const val STATE_DEBOUNCE_MS: Long = 2_000L

    /**
     * Whether the reader counts as at the bottom: the newest
     * message is visible ([isAtBottom]), or the estimated
     * distance from the bottom is within the leeway. An
     * unmeasured viewport (first frame) counts as bottom —
     * the thread opens at the bottom by layout.
     */
    fun withinBottomLeeway(
        isAtBottom: Boolean,
        scrolledPx: Float,
        viewportHeightPx: Int,
    ): Boolean = isAtBottom ||
        viewportHeightPx <= 0 ||
        scrolledPx <= BOTTOM_LEEWAY_SCREENS * viewportHeightPx

    /** Whether a pending bottom/scrolled transition may commit now. */
    fun stateTransitionDue(pendingSinceMs: Long, nowMs: Long): Boolean =
        nowMs - pendingSinceMs >= STATE_DEBOUNCE_MS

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
