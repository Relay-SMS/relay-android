/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 67 — last active / presence: the timing policy. The
 * heartbeat is due every 20 s, the active window is 10 minutes, and
 * the last-seen buckets step through Telegram-style wording
 * boundaries.
 */
class PresencePolicyTest {

    @Test
    fun `a heartbeat is due at 20 seconds, not before`() {
        assertThat(PresencePolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 20_999L)).isFalse()
        assertThat(PresencePolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 21_000L)).isTrue()
    }

    @Test
    fun `heartbeat backs off when the peer never answers`() {
        // First minute: the live 20 s cadence (was two
        // minutes until the 2026-12-16 diagnostics delta).
        assertThat(PresencePolicy.heartbeatIntervalMs(0L)).isEqualTo(20_000L)
        assertThat(PresencePolicy.heartbeatIntervalMs(59_999L)).isEqualTo(20_000L)
        // Then a minute, then five minutes for a long stare.
        assertThat(PresencePolicy.heartbeatIntervalMs(60_000L)).isEqualTo(60_000L)
        assertThat(PresencePolicy.heartbeatIntervalMs(119_999L)).isEqualTo(60_000L)
        assertThat(PresencePolicy.heartbeatIntervalMs(599_999L)).isEqualTo(60_000L)
        assertThat(PresencePolicy.heartbeatIntervalMs(600_000L)).isEqualTo(300_000L)
        assertThat(PresencePolicy.heartbeatIntervalMs(3_600_000L)).isEqualTo(300_000L)
    }

    @Test
    fun `backoff heartbeat due reads the episode age`() {
        val start = 1_000_000L
        // 30 s into the episode, 20 s since the last send: due.
        assertThat(
            PresencePolicy.heartbeatDue(start + 10_000L, start, start + 30_000L),
        ).isTrue()
        // Five minutes in, 30 s since the last send: not due
        // (the interval is a minute by then).
        assertThat(
            PresencePolicy.heartbeatDue(
                start + 270_000L,
                start,
                start + 300_000L,
            ),
        ).isFalse()
        assertThat(
            PresencePolicy.heartbeatDue(
                start + 270_000L,
                start,
                start + 330_000L,
            ),
        ).isTrue()
    }

    @Test
    fun `active holds for 10 minutes, then drops`() {
        assertThat(PresencePolicy.isActive(lastSeenMs = 1_000L, nowMs = 601_000L)).isTrue()
        assertThat(PresencePolicy.isActive(lastSeenMs = 1_000L, nowMs = 601_001L)).isFalse()
    }

    @Test
    fun `a heartbeat inside the window keeps the peer active`() {
        // Heartbeat at 20 s, window from there: still active at 60 s.
        assertThat(PresencePolicy.isActive(lastSeenMs = 21_000L, nowMs = 60_000L)).isTrue()
        assertThat(PresencePolicy.isActive(lastSeenMs = 21_000L, nowMs = 621_001L)).isFalse()
    }

    @Test
    fun `under a minute is just now`() {
        assertThat(PresencePolicy.lastSeenBucket(1_000L, 60_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.JustNow)
    }

    @Test
    fun `one to 59 minutes are the minutes bucket`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 60_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Minutes(1))
        assertThat(PresencePolicy.lastSeenBucket(0L, 5 * 60_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Minutes(5))
        assertThat(PresencePolicy.lastSeenBucket(0L, 59 * 60_000L + 59_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Minutes(59))
    }

    @Test
    fun `the second hour is an hour ago`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 60 * 60_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.AnHour)
        assertThat(PresencePolicy.lastSeenBucket(0L, 119 * 60_000L + 59_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.AnHour)
    }

    @Test
    fun `two to 23 hours are the hours bucket`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 2 * 3_600_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Hours(2))
        assertThat(PresencePolicy.lastSeenBucket(0L, 23 * 3_600_000L + 3_599_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Hours(23))
    }

    @Test
    fun `the second day is yesterday`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 24 * 3_600_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Yesterday)
        assertThat(PresencePolicy.lastSeenBucket(0L, 47 * 3_600_000L + 3_599_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Yesterday)
    }

    @Test
    fun `two to six days are the days bucket`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 2 * 86_400_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Days(2))
        assertThat(PresencePolicy.lastSeenBucket(0L, 6 * 86_400_000L + 86_399_999L))
            .isEqualTo(PresencePolicy.LastSeenBucket.Days(6))
    }

    @Test
    fun `a week or more is a long time ago`() {
        assertThat(PresencePolicy.lastSeenBucket(0L, 7 * 86_400_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.LongAgo)
        assertThat(PresencePolicy.lastSeenBucket(0L, 365 * 86_400_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.LongAgo)
    }

    @Test
    fun `a future timestamp reads as just now`() {
        assertThat(PresencePolicy.lastSeenBucket(60_000L, 1_000L))
            .isEqualTo(PresencePolicy.LastSeenBucket.JustNow)
    }

    // Gate-restart (2026-12-14): Carrier-safe / presence
    // toggle flips while the thread is already open.
    @Test
    fun `gate opening while visible restarts presence`() {
        assertThat(
            PresencePolicy.shouldRestartOnGateOpen(
                previousAllowed = false,
                allowed = true,
                threadVisible = true,
            ),
        ).isTrue()
    }

    @Test
    fun `gate opening while not visible does not restart presence`() {
        assertThat(
            PresencePolicy.shouldRestartOnGateOpen(
                previousAllowed = false,
                allowed = true,
                threadVisible = false,
            ),
        ).isFalse()
    }

    @Test
    fun `first snapshot never restarts presence`() {
        assertThat(
            PresencePolicy.shouldRestartOnGateOpen(
                previousAllowed = null,
                allowed = true,
                threadVisible = true,
            ),
        ).isFalse()
        assertThat(
            PresencePolicy.shouldStopOnGateClose(
                previousAllowed = null,
                allowed = false,
            ),
        ).isFalse()
    }

    @Test
    fun `gate closing stops presence, staying open does not restart`() {
        assertThat(
            PresencePolicy.shouldStopOnGateClose(
                previousAllowed = true,
                allowed = false,
            ),
        ).isTrue()
        assertThat(
            PresencePolicy.shouldRestartOnGateOpen(
                previousAllowed = true,
                allowed = true,
                threadVisible = true,
            ),
        ).isFalse()
    }

    @Test
    fun `cooldown refusal retries at cooldown end plus slack`() {
        assertThat(
            PresencePolicy.retryDelayMs(
                nowMs = 1_000L,
                cooldownUntilMs = 61_000L,
                canSend = false,
                retryMs = 30_000L,
                slackMs = 1_000L,
            ),
        ).isEqualTo(61_000L)
    }

    @Test
    fun `transient send failure retries after the retry delay`() {
        assertThat(
            PresencePolicy.retryDelayMs(
                nowMs = 1_000L,
                cooldownUntilMs = 0L,
                canSend = true,
                retryMs = 30_000L,
                slackMs = 1_000L,
            ),
        ).isEqualTo(30_000L)
    }

    @Test
    fun `closed gate without cooldown arms no retry`() {
        assertThat(
            PresencePolicy.retryDelayMs(
                nowMs = 1_000L,
                cooldownUntilMs = 0L,
                canSend = false,
                retryMs = 30_000L,
                slackMs = 1_000L,
            ),
        ).isNull()
    }
}
