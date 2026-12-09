/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AvatarChunkRepairSchedulerTest {

    private fun recorder(): E2eFailureRecorder = mockk(relaxed = true)

    @Test
    fun `spacing refusal still retries after interval with fresh missing indices`() = runTest {
        var now = 1_000L
        var missing: Pair<Int, List<Int>>? = 20 to listOf(1, 2, 3, 4, 5)
        val sent = mutableListOf<List<Int>>()
        val scheduler = AvatarChunkRepairScheduler(
            recorder = recorder(),
            scope = TestScope(testScheduler),
            nowMs = { now },
        )
        val attempt = AvatarChunkRepairScheduler.Attempt(
            missing = { missing },
            isComplete = { false },
            send = {
                sent += it.second
                true
            },
        )

        assertThat(scheduler.observe("peer|hash|1", attempt)).isTrue()
        now += 1_000L
        missing = 20 to listOf(2, 3, 4, 5, 6)
        assertThat(scheduler.observe("peer|hash|1", attempt)).isFalse()
        assertThat(sent).hasSize(1)

        now += 64_000L
        advanceTimeBy(65_000L)
        runCurrent()

        assertThat(sent).containsExactly(
            listOf(1, 2, 3, 4, 5),
            listOf(2, 3, 4, 5, 6),
        ).inOrder()
        scheduler.cancel("peer|hash|1")
    }

    @Test
    fun `completion before retry stops further asks`() = runTest {
        var now = 1_000L
        var complete = false
        var sends = 0
        val scheduler = AvatarChunkRepairScheduler(
            recorder = recorder(),
            scope = TestScope(testScheduler),
            nowMs = { now },
        )
        val attempt = AvatarChunkRepairScheduler.Attempt(
            missing = { 20 to listOf(1) },
            isComplete = { complete },
            send = {
                sends += 1
                true
            },
        )

        assertThat(scheduler.observe("peer|hash|1", attempt)).isTrue()
        complete = true
        now += 65_000L
        advanceTimeBy(65_000L)
        runCurrent()

        assertThat(sends).isEqualTo(1)
        scheduler.cancel("peer|hash|1")
    }

    @Test
    fun `scheduled retries are bounded even when radio sends refuse`() = runTest {
        var now = 1_000L
        var sends = 0
        val scheduler = AvatarChunkRepairScheduler(
            recorder = recorder(),
            scope = TestScope(testScheduler),
            nowMs = { now },
        )
        val attempt = AvatarChunkRepairScheduler.Attempt(
            missing = { 20 to listOf(1) },
            isComplete = { false },
            send = {
                sends += 1
                false
            },
        )

        assertThat(scheduler.observe("peer|hash|1", attempt)).isFalse()
        repeat(12) {
            now += 65_000L
            advanceTimeBy(65_000L)
            runCurrent()
        }

        // Initial attempt plus at most MAX_REQUESTS scheduled attempts.
        assertThat(sends).isEqualTo(1 + AvatarChunkRepairScheduler.MAX_REQUESTS)
        scheduler.cancel("peer|hash|1")
    }

    @Test
    fun `exhausted budget wakes after quiet reset and stays bounded`() = runTest {
        var now = 1_000L
        var sends = 0
        val scheduler = AvatarChunkRepairScheduler(
            recorder = recorder(),
            scope = TestScope(testScheduler),
            nowMs = { now },
            maxRequests = 2,
        )
        val attempt = AvatarChunkRepairScheduler.Attempt(
            missing = { 20 to listOf(1, 2, 3, 4, 5) },
            isComplete = { false },
            send = {
                sends += 1
                true
            },
        )

        assertThat(scheduler.observe("peer|hash|1", attempt)).isTrue()
        // Second ask via the scheduled retry; budget now exhausted.
        now += 65_000L
        advanceTimeBy(65_000L)
        runCurrent()
        assertThat(sends).isEqualTo(2)
        // A repeat profile packet is refused max-asks, no send.
        assertThat(scheduler.observe("peer|hash|1", attempt)).isFalse()
        assertThat(sends).isEqualTo(2)

        // The quiet-reset wake refills the budget without any
        // new profile packet, then asks resume spaced.
        now += AvatarChunkRepairScheduler.RESET_MS
        advanceTimeBy(AvatarChunkRepairScheduler.RESET_MS)
        runCurrent()
        assertThat(sends).isEqualTo(3)
        now += 65_000L
        advanceTimeBy(65_000L)
        runCurrent()
        assertThat(sends).isEqualTo(4)

        // Second quiet-reset cycle: wake, then spaced ask.
        now += AvatarChunkRepairScheduler.RESET_MS
        advanceTimeBy(AvatarChunkRepairScheduler.RESET_MS)
        runCurrent()
        assertThat(sends).isEqualTo(5)
        now += 65_000L
        advanceTimeBy(65_000L)
        runCurrent()
        assertThat(sends).isEqualTo(6)
        // Cycles exhausted: no further wake is armed.
        now += AvatarChunkRepairScheduler.RESET_MS
        advanceTimeBy(AvatarChunkRepairScheduler.RESET_MS)
        runCurrent()
        assertThat(sends).isEqualTo(6)
        scheduler.cancel("peer|hash|1")
    }

    @Test
    fun `shrinking missing count resets the no-progress budget`() = runTest {
        var now = 1_000L
        var missingCount = 5
        var sends = 0
        val scheduler = AvatarChunkRepairScheduler(
            recorder = recorder(),
            scope = TestScope(testScheduler),
            nowMs = { now },
            maxRequests = 1,
        )
        val attempt = AvatarChunkRepairScheduler.Attempt(
            missing = { 20 to (1..missingCount).toList() },
            isComplete = { false },
            send = {
                sends += 1
                true
            },
        )

        assertThat(scheduler.observe("peer|hash|1", attempt)).isTrue()
        now += 65_000L
        // Same missing count: budget exhausted, refused.
        assertThat(scheduler.observe("peer|hash|1", attempt)).isFalse()
        // Repair chunks landed: progress refills the budget.
        missingCount = 3
        now += 65_000L
        assertThat(scheduler.observe("peer|hash|1", attempt)).isTrue()
        assertThat(sends).isEqualTo(2)
        scheduler.cancel("peer|hash|1")
    }
}
