/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Disappearing messages — the tablet's `set_disappearing_timer`
 * frame, driven without a socket (see
 * [ClientActionSenderHarness]): awaited like a delete (nothing
 * is applied locally first), a refusal failing with the hub's
 * code so the thread shows the phone's own dialogs. Split out
 * of [ClientActionSenderTest] like the E2E suite.
 */
class ClientActionSenderDisappearingTest {

    @Test fun `setDisappearingTimer sends the frame and completes on an ok action_result`() =
        runTest {
            val h = harness()

            val deferred = async { h.sender.setDisappearingTimer(7L, 3_600_000L) }
            runCurrent()
            val frame = sentFrame(h)
            assertThat(frame.actionType()).isEqualTo("set_disappearing_timer")
            assertThat(frame["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(frame["timer_ms"]?.jsonPrimitive?.content).isEqualTo("3600000")

            h.sender.onActionResult(
                SyncProtocol.ActionResult(
                    action = "set_disappearing_timer",
                    conversationId = "7",
                    ok = true,
                ),
            )
            advanceUntilIdle()

            assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
        }

    @Test fun `turning the timer off still carries timer_ms 0 on the wire`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setDisappearingTimer(7L, 0L) }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("set_disappearing_timer")
        // `encodeDefaults = false` must not drop the 0 the hub
        // reads the pick from.
        assertThat(frame["timer_ms"]?.jsonPrimitive?.content).isEqualTo("0")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "set_disappearing_timer",
                conversationId = "7",
                ok = true,
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `a refused pick fails with the hub code, not its message`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setDisappearingTimer(7L, 3_600_000L) }
        runCurrent()
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "set_disappearing_timer",
                conversationId = "7",
                ok = false,
                code = SyncProtocol.MessageFailed.PEER_NOT_CAPABLE,
                message = "Disappearing messages can't be changed until everyone " +
                    "in this conversation has updated Relay. Nothing was changed.",
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(
            Outcome.Failure(AppError.Validation("peer_not_capable")),
        )
    }

    @Test fun `an offline pick fails fast without waiting`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.setDisappearingTimer(7L, 3_600_000L)

        assertThat(result).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    @Test fun `a pick that hears nothing back times out`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setDisappearingTimer(7L, 3_600_000L) }
        runCurrent()
        advanceTimeBy(ClientActionSender.DISAPPEARING_TIMEOUT_MS + 1)
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.Network()))
    }

    @Test fun `a session end fails a pending pick offline`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setDisappearingTimer(7L, 3_600_000L) }
        runCurrent()
        h.sender.onSessionEnded()
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }
}
