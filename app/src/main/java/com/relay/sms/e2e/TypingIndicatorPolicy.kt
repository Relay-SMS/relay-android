/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 62 — typing indicators (Relay-to-Relay, data SMS): the
 * timing policy, as pure logic (no Android APIs, no radio) so the
 * frame budget and the expiry rule are unit-testable on the JVM.
 *
 * The frame budget — why typing cannot spam SMS:
 * - START goes out ONCE, on the first keystroke after silence
 *   (see [typingAction]): typing more characters sends nothing
 *   new until the heartbeat is due.
 * - HEARTBEAT re-sends START every [HEARTBEAT_MS] while the user
 *   keeps typing — one data SMS per 5 s of continuous typing, and
 *   each one also refreshes the receiver's expiry clock.
 * - STOP goes out once, when the draft empties or the message is
 *   sent (or the thread is left).
 * - A 30-second typing burst therefore costs at most 7 data SMS
 *   (1 start + 5 heartbeats + 1 stop) — and a data SMS is
 *   invisible and never stored, so the peer's phone shows
 *   nothing for any of them.
 *
 * The receiver expires the indicator [EXPIRY_MS] after the last
 * START it saw (see [isTypingExpired]), so a lost STOP — or a
 * peer whose app was killed mid-typing — can never leave a stuck
 * "typing…" behind: the heartbeat interval is half the expiry,
 * so a live typist always refreshes before the clock runs out,
 * and a dead one is gone within 10 s.
 */
object TypingIndicatorPolicy {

    /** Re-send START while still typing, at most this often. */
    const val HEARTBEAT_MS: Long = 5_000L

    /** A typing indicator dies this long after its last heartbeat. */
    const val EXPIRY_MS: Long = 10_000L

    /** What the sender should do on a draft change. */
    enum class TypingAction {
        /** Send a START packet (first keystroke after silence). */
        START,

        /** Send a STOP packet (draft emptied / message sent). */
        STOP,

        /** Nothing to send (still typing, or still silent). */
        NONE,
    }

    /**
     * The draft-change decision: START only on the
     * silent → typing edge, STOP only on the typing → silent
     * edge — every keystroke in between is [TypingAction.NONE],
     * so typing a long message sends nothing until the
     * heartbeat is due.
     */
    fun typingAction(currentlyTyping: Boolean, draftEmpty: Boolean): TypingAction = when {
        !currentlyTyping && !draftEmpty -> TypingAction.START
        currentlyTyping && draftEmpty -> TypingAction.STOP
        else -> TypingAction.NONE
    }

    /**
     * Whether a heartbeat is due: still typing, and the last
     * START went out at least [HEARTBEAT_MS] ago.
     */
    fun heartbeatDue(lastSentAtMs: Long, nowMs: Long): Boolean =
        nowMs - lastSentAtMs >= HEARTBEAT_MS

    /** Whether the receiver should drop an indicator last seen at [lastSeenMs]. */
    fun isTypingExpired(lastSeenMs: Long, nowMs: Long): Boolean =
        nowMs - lastSeenMs > EXPIRY_MS
}
