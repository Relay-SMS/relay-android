/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.receiver

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The goAsync watchdog behind the 2026-12-10 SMS_DELIVER ANR fix:
 * the broadcast is released exactly once, by whichever of the work
 * or the watchdog gets there first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingBroadcastGuardTest {

    @Test
    fun `watchdog releases the broadcast at the timeout`() = runTest {
        var finishes = 0
        val guard = PendingBroadcastGuard("test", { finishes++ }, timeoutMs = 7_000)
        guard.arm(this, StandardTestDispatcher(testScheduler))
        advanceTimeBy(6_999)
        runCurrent()
        assertThat(finishes).isEqualTo(0)
        advanceTimeBy(1)
        runCurrent()
        assertThat(finishes).isEqualTo(1)
    }

    @Test
    fun `early finish wins and the watchdog does not finish again`() = runTest {
        var finishes = 0
        val guard = PendingBroadcastGuard("test", { finishes++ }, timeoutMs = 7_000)
        guard.arm(this, StandardTestDispatcher(testScheduler))
        guard.finish()
        guard.finish()
        advanceTimeBy(10_000)
        runCurrent()
        assertThat(finishes).isEqualTo(1)
    }

    @Test
    fun `a throwing finish action is swallowed`() = runTest {
        val guard = PendingBroadcastGuard("test", { error("already finished") })
        guard.finish()
        // Second call is a no-op; reaching here is the assertion.
        guard.finish()
        assertThat(true).isTrue()
    }
}
