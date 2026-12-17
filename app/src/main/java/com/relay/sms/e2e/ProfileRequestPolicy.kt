/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * When entering a thread may ask a peer to re-send its
 * profile (2026-12-17 unlock +8 audit).
 *
 * A missing or incomplete stored profile is a real repair:
 * ask on the existing no-response backoff (5 m → 30 m →
 * 2 h → 12 h). A COMPLETE stored profile — record held, and
 * the thumbnail file held when the record names one — is
 * not: the ask only hunts a profile-change burst that was
 * lost in transit, while the peer's edit fan-out,
 * establishment send and announce-on-enter already cover
 * the change. Asking on every thread entry (the old shape:
 * first entry after the persisted clock shipped had no
 * entry and asked at once, then every 12 hours forever,
 * because an unchanged profile answers with silence and
 * silence reads as unanswered) spends a Handshake segment
 * per peer for a profile already held whole — Kristin:
 * no handshake unless needed.
 *
 * So a complete profile SEEDS the clock without sending
 * (first sight, or the record changed since the last ask —
 * the peer answered or pushed, which is the proof the ask
 * was hunting), and the lost-burst safety net re-asks at
 * most once a week, only on a thread entry after that.
 */
internal object ProfileRequestPolicy {

    /** What entering the thread may do about this peer's profile. */
    enum class Decision {
        /** Record the held stamp and send nothing. */
        SEED,

        /** Send the profile request now. */
        SEND,

        /** Send nothing; the spacing has not elapsed. */
        WAIT,
    }

    /** Complete-profile safety-net spacing: one ask a week at most. */
    const val COMPLETE_INTERVAL_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** No-response backoff for a missing/incomplete profile. */
    val INCOMPLETE_BACKOFF_MS: List<Long> = listOf(
        5 * 60 * 1000L,
        30 * 60 * 1000L,
        2 * 60 * 60 * 1000L,
        12 * 60 * 60 * 1000L,
    )

    /**
     * The decision for one thread entry. [complete] is the
     * stored-record shape, [knownStamp] its stamp (0 when no
     * record), [previous] the persisted ask record (null on
     * first sight), [now] the entry time.
     */
    fun decide(
        complete: Boolean,
        knownStamp: Long,
        previous: AutomaticSignalClock.Entry?,
        now: Long,
    ): Decision = when {
        complete && (previous == null || previous.stamp != knownStamp) ->
            Decision.SEED
        complete ->
            if (now - previous!!.atMs >= COMPLETE_INTERVAL_MS) {
                Decision.SEND
            } else {
                Decision.WAIT
            }
        previous == null -> Decision.SEND
        // The record changed since the last ask: the peer
        // answered or pushed — a still-incomplete record is
        // a fresh repair, not a repeat.
        previous.stamp != knownStamp -> Decision.SEND
        else -> {
            val spacing = INCOMPLETE_BACKOFF_MS[
                minOf(previous.count, INCOMPLETE_BACKOFF_MS.lastIndex),
            ]
            if (now - previous.atMs >= spacing) Decision.SEND else Decision.WAIT
        }
    }
}
