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
        repeat(5) {
            now += 65_000L
            advanceTimeBy(65_000L)
            runCurrent()
        }

        // Initial attempt plus at most three scheduled attempts.
        assertThat(sends).isEqualTo(4)
    }
}
