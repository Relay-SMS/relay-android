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
 * The deferrable automatic-SMS budget (2026-12-29 carrier
 * audit): fan-out kinds share one persisted bucket, bursts
 * are capped, refill is slow, interactive kinds never draw.
 */
class AutomaticSendBudgetTest {

    @Test
    fun `burst is capped then refills slowly`() {
        val clock = AutomaticSignalClock(null as java.io.File?)
        val now = 1_000_000L
        repeat(AutomaticSendBudget.BURST.toInt()) {
            assertThat(
                AutomaticSendBudget.tryAcquire(
                    clock,
                    DataSmsKind.CAPABILITY,
                    now,
                ),
            ).isTrue()
        }
        assertThat(
            AutomaticSendBudget.tryAcquire(clock, DataSmsKind.PROBE, now),
        ).isFalse()
        // Half a refill interval is not a whole token yet.
        assertThat(
            AutomaticSendBudget.tryAcquire(
                clock,
                DataSmsKind.BOOT_STATUS_REQUEST,
                now + AutomaticSendBudget.REFILL_MS / 2,
            ),
        ).isFalse()
        assertThat(
            AutomaticSendBudget.tryAcquire(
                clock,
                DataSmsKind.BOOT_STATUS_REQUEST,
                now + AutomaticSendBudget.REFILL_MS,
            ),
        ).isTrue()
    }

    @Test
    fun `interactive and paced kinds never draw`() {
        val clock = AutomaticSignalClock(null as java.io.File?)
        val now = 2_000_000L
        repeat(50) {
            assertThat(
                AutomaticSendBudget.tryAcquire(clock, DataSmsKind.PRESENCE, now),
            ).isTrue()
            assertThat(
                AutomaticSendBudget.tryAcquire(clock, DataSmsKind.BUNDLE, now),
            ).isTrue()
            assertThat(
                AutomaticSendBudget.tryAcquire(
                    clock,
                    DataSmsKind.WEBRTC_SIGNAL,
                    now,
                ),
            ).isTrue()
        }
        // The deferrable bucket is still full afterwards.
        assertThat(
            AutomaticSendBudget.tryAcquire(clock, DataSmsKind.PROFILE, now),
        ).isTrue()
    }

    @Test
    fun `long idle refills to the cap, never past it`() {
        val (allowed, tokens) = AutomaticSendBudget.step(
            tokensMilli = 0L,
            storedAtMs = 0L,
            nowMs = 24L * 60 * 60 * 1000,
        )
        assertThat(allowed).isTrue()
        assertThat(tokens)
            .isEqualTo((AutomaticSendBudget.BURST - 1) * 1_000L)
    }
}
