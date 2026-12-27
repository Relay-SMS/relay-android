/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 62 — typing indicators (Relay-to-Relay): the timing
 * policy, as pure logic (no Android APIs, no radio) so the
 * frame budget and the expiry rule are unit-testable on the JVM.
 *
 * Timing depends on the transport the typing packet rides
 * ([TypingTransport] / [timingFor]):
 * - SMS (the fallback, and today the only peer transport): every
 *   packet costs a data SMS, so START is delayed
 *   [SMS_START_DELAY_MS] after the first keystroke — a quick
 *   reply typed and sent inside that window sends no typing
 *   packet at all. An episode sustained past the delay sends
 *   START once, then a heartbeat every [SMS_HEARTBEAT_MS].
 * - DIRECT (a live peer-to-peer channel, e.g. WebRTC): packets
 *   are free, so START goes out on the first keystroke and the
 *   heartbeat keeps the original [DIRECT_HEARTBEAT_MS] cadence.
 *
 * The frame budget — why typing cannot spam SMS:
 * - START goes out ONCE per episode (see [typingAction] plus the
 *   start delay): typing more characters sends nothing new
 *   until the heartbeat is due, and further keystrokes never
 *   reset the pending-start clock.
 * - HEARTBEAT re-sends START while the user keeps typing — on
 *   SMS one data SMS per 10 s of continuous typing — and each
 *   one also refreshes the receiver's expiry clock.
 * - STOP goes out once when the draft empties or the thread is
 *   left; sending the message sends NO stop (the arriving
 *   message clears the receiver's indicator). Emptying,
 *   sending or leaving inside the start delay cancels the
 *   pending START, so the whole episode costs nothing.
 * - A 30-second SMS typing burst therefore costs at most 4 data
 *   SMS (1 start + 2 heartbeats + 1 stop; 3 when the message
 *   itself ends the episode) — and a data SMS is invisible and
 *   never stored, so the peer's phone shows nothing for any of
 *   them.
 *
 * The receiver expires the indicator [EXPIRY_MS] after the last
 * START it saw (see [isTypingExpired]), so a lost STOP — or a
 * peer whose app was killed mid-typing — can never leave a stuck
 * "typing…" behind: on each transport the heartbeat interval is
 * half the expiry, so a live typist always refreshes before the
 * clock runs out (even with one heartbeat lost), and a dead one
 * is gone within the expiry.
 */
object TypingIndicatorPolicy {

    /** Which transport a typing packet rides to the peer. */
    enum class TypingTransport {
        /** Data SMS: every packet costs a segment. */
        SMS,

        /** A live direct peer channel: packets are free. */
        DIRECT,
    }

    /** The timing for one [TypingTransport]. */
    data class Timing(
        /** Wait this long after the first keystroke before START. */
        val startDelayMs: Long,

        /** Re-send START while still typing, at most this often. */
        val heartbeatMs: Long,

        /** A typing indicator dies this long after its last heartbeat. */
        val expiryMs: Long,
    )

    /** SMS: sustained typing this long before START goes out. */
    const val SMS_START_DELAY_MS: Long = 1_800L

    /** SMS: re-send START while still typing, at most this often. */
    const val SMS_HEARTBEAT_MS: Long = 10_000L

    /** SMS: a typing indicator dies this long after its last heartbeat. */
    const val SMS_EXPIRY_MS: Long = 20_000L

    /** Direct: START is immediate — the packets cost nothing. */
    const val DIRECT_START_DELAY_MS: Long = 0L

    /** Direct: re-send START while still typing, at most this often. */
    const val DIRECT_HEARTBEAT_MS: Long = 5_000L

    /** Direct: a typing indicator dies this long after its last heartbeat. */
    const val DIRECT_EXPIRY_MS: Long = 10_000L

    /**
     * The heartbeat for the transport typing rides today (SMS).
     * Callers that know the transport should read [timingFor]
     * instead; this stays as the SMS default.
     */
    const val HEARTBEAT_MS: Long = SMS_HEARTBEAT_MS

    /**
     * The receiver expiry for the transport typing rides today
     * (SMS) — the receive-side store arms its clear job from
     * this. A direct-channel receiver should expire on
     * [DIRECT_EXPIRY_MS] instead.
     */
    const val EXPIRY_MS: Long = SMS_EXPIRY_MS

    /** The [Timing] for [transport]. */
    fun timingFor(transport: TypingTransport): Timing = when (transport) {
        TypingTransport.SMS -> Timing(SMS_START_DELAY_MS, SMS_HEARTBEAT_MS, SMS_EXPIRY_MS)
        TypingTransport.DIRECT -> Timing(DIRECT_START_DELAY_MS, DIRECT_HEARTBEAT_MS, DIRECT_EXPIRY_MS)
    }

    /** What the sender should do on a draft change. */
    enum class TypingAction {
        /** Begin a typing episode (subject to the start delay). */
        START,

        /** Send a STOP packet (draft emptied / thread left). */
        STOP,

        /** Nothing to send (still typing, or still silent). */
        NONE,
    }

    /**
     * The draft-change decision: START only on the
     * silent → typing edge, STOP only on the typing → silent
     * edge — every keystroke in between is [TypingAction.NONE],
     * so typing a long message sends nothing until the
     * heartbeat is due. While a START is still pending inside
     * its delay the episode is not [currentlyTyping] yet, so
     * further keystrokes also read as START; the caller keeps
     * the original pending clock instead of re-arming it, and
     * an emptied draft in that window reads as NONE — the
     * caller cancels the pending START and sends nothing.
     */
    fun typingAction(currentlyTyping: Boolean, draftEmpty: Boolean): TypingAction = when {
        !currentlyTyping && !draftEmpty -> TypingAction.START
        currentlyTyping && draftEmpty -> TypingAction.STOP
        else -> TypingAction.NONE
    }

    /**
     * Whether a pending START may go out: the episode has been
     * sustained for the transport's start delay since its first
     * keystroke at [pendingSinceMs]. Always true on a direct
     * channel (zero delay).
     */
    fun startDue(pendingSinceMs: Long, nowMs: Long, timing: Timing): Boolean =
        nowMs - pendingSinceMs >= timing.startDelayMs

    /**
     * Whether a heartbeat is due: still typing, and the last
     * START went out at least [heartbeatMs] ago.
     */
    fun heartbeatDue(lastSentAtMs: Long, nowMs: Long, heartbeatMs: Long = HEARTBEAT_MS): Boolean =
        nowMs - lastSentAtMs >= heartbeatMs

    /** Whether the receiver should drop an indicator last seen at [lastSeenMs]. */
    fun isTypingExpired(lastSeenMs: Long, nowMs: Long, expiryMs: Long = EXPIRY_MS): Boolean =
        nowMs - lastSeenMs > expiryMs
}
