/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.model

/**
 * Disappearing messages — the timer durations Relay offers, and
 * the validity rule every layer shares.
 *
 * A conversation carries at most one timer
 * ([Conversation.disappearingTimerMs], `null` = off) plus the
 * moment it last changed ([Conversation.disappearingChangedAt]).
 * Every message stored while a timer is on snapshots it
 * ([Message.disappearingTimerMs]) so a later timer change never
 * rewrites the fate of messages already exchanged: turning the
 * timer off, or picking a different duration, only affects
 * messages from that change on. The snapshot is what the expiry
 * ([Message.expiresAt]) is computed from — outgoing messages from
 * their send date, incoming messages from the moment they are
 * first read.
 *
 * The offered durations are the whole contract with the peer:
 * the wire carries seconds, and a value outside [OPTIONS_SECONDS]
 * is not a timer Relay set. [isValidSeconds] / [isValidMs] are
 * the check a receiver runs before applying a peer's change.
 * The repository itself stays lenient (any positive value is
 * stored as-is) so an unvalidated peer value can never crash
 * the receive path; the UI labels an unlisted value with the
 * closest offered duration.
 */
object DisappearingTimer {

    /** The offered durations, in seconds, shortest first. Off is `null`, never 0. */
    val OPTIONS_SECONDS: List<Long> = listOf(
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

    /** [OPTIONS_SECONDS] in milliseconds — the unit the conversation/message columns store. */
    val OPTIONS_MS: List<Long> = OPTIONS_SECONDS.map { it * 1_000L }

    /** `true` when [seconds] is one of the offered durations. */
    fun isValidSeconds(seconds: Long): Boolean = seconds in OPTIONS_SECONDS

    /** `true` when [seconds] is one of the offered durations. */
    fun isValidSeconds(seconds: Int): Boolean = isValidSeconds(seconds.toLong())

    /** `true` when [ms] is one of the offered durations, in milliseconds. */
    fun isValidMs(ms: Long): Boolean = ms in OPTIONS_MS
}
