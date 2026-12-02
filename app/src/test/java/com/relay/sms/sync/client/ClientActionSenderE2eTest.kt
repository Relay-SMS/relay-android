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
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.e2e.ProbeGate
import com.relay.sms.e2e.ProbeResult
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Gap 8 — the tablet's `set_e2e_verified` / `retry_e2e_probe`
 * frames, driven without a socket (see [ClientActionSenderHarness]):
 * both are awaited like a dial (one at a time, answered by
 * `action_result`), the retry's answer mapping to the hub path's
 * own [ProbeResult]. Split out of [ClientActionSenderTest] when
 * the dial / end-call suites showed the pattern (the same
 * split-out precedent as [ClientActionSenderReadReceiptTest]).
 */
class ClientActionSenderE2eTest {

    // -- set_e2e_verified -------------------------------------------

    @Test fun `setE2eVerified sends a frame and completes on an ok action_result`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setE2eVerified("+33612345678", true) }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("set_e2e_verified")
        assertThat(frame["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(frame["verified"]?.jsonPrimitive?.content).isEqualTo("true")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(action = "set_e2e_verified", address = "+33612345678", ok = true),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `a refused setE2eVerified fails with the hub message`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setE2eVerified("+33612345678", true) }
        runCurrent()
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "set_e2e_verified",
                address = "+33612345678",
                ok = false,
                code = "internal",
                message = "Encryption sync isn't available on this phone.",
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(
            Outcome.Failure(
                AppError.Validation("Encryption sync isn't available on this phone."),
            ),
        )
    }

    @Test fun `a refused setE2eVerified falls back to the code when there is no message`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setE2eVerified("+33612345678", false) }
        runCurrent()
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "set_e2e_verified",
                address = "+33612345678",
                ok = false,
                code = "internal",
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(
            Outcome.Failure(AppError.Validation("internal")),
        )
    }

    @Test fun `setE2eVerified with a blank address fails without a frame`() = runTest {
        val h = harness()

        val result = h.sender.setE2eVerified("   ", true)

        assertThat(result).isEqualTo(Outcome.Failure(AppError.Validation("no address")))
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `an offline setE2eVerified fails fast without waiting`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.setE2eVerified("+33612345678", true)

        assertThat(result).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    @Test fun `a setE2eVerified that hears nothing back times out`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setE2eVerified("+33612345678", true) }
        runCurrent()
        advanceTimeBy(ClientActionSender.E2E_ACTION_TIMEOUT_MS + 1)
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.Network()))
    }

    @Test fun `a session end fails a pending setE2eVerified offline`() = runTest {
        val h = harness()

        val deferred = async { h.sender.setE2eVerified("+33612345678", true) }
        runCurrent()
        h.sender.onSessionEnded()
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    // -- set_display_setting ----------------------------------------

    @Test fun `setDisplaySetting sends a frame and completes on an ok action_result`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
            )
        }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("set_display_setting")
        assertThat(frame["setting"]?.jsonPrimitive?.content).isEqualTo("show_avatars")
        assertThat(frame["value"]?.jsonPrimitive?.content).isEqualTo("false")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(action = "set_display_setting", ok = true),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `setDisplaySetting sends preview_lines as a number`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.setDisplaySetting(SyncProtocol.SetDisplaySetting.forPreviewLines(1))
        }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("set_display_setting")
        assertThat(frame["setting"]?.jsonPrimitive?.content).isEqualTo("preview_lines")
        assertThat(frame["value"]?.jsonPrimitive?.content).isEqualTo("1")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(action = "set_display_setting", ok = true),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `a refused setDisplaySetting fails with the hub message`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("carrier_pigeon", true),
            )
        }
        runCurrent()
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "set_display_setting",
                ok = false,
                code = "unknown_setting",
                message = "Unknown display setting.",
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(
            Outcome.Failure(AppError.Validation("Unknown display setting.")),
        )
    }

    @Test fun `an offline setDisplaySetting fails fast without waiting`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.setDisplaySetting(
            SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
        )

        assertThat(result).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    @Test fun `a setDisplaySetting that hears nothing back times out`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
            )
        }
        runCurrent()
        advanceTimeBy(ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS + 1)
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.Network()))
    }

    @Test fun `a session end fails a pending setDisplaySetting offline`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
            )
        }
        runCurrent()
        h.sender.onSessionEnded()
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    // -- retry_e2e_probe --------------------------------------------

    @Test fun `retryE2eProbe sends a frame with the thread address and method`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.retryE2eProbe(7L, SyncProtocol.RetryE2eProbe.METHOD_STANDARD)
        }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("retry_e2e_probe")
        assertThat(frame["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(frame["method"]?.jsonPrimitive?.content).isEqualTo("standard")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(action = "retry_e2e_probe", address = "+33612345678", ok = true),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Success(ProbeResult.Sent()))
    }

    @Test fun `a successful retry carries budget_exhausted through`() = runTest {
        val h = harness()

        val deferred = async {
            h.sender.retryE2eProbe(7L, SyncProtocol.RetryE2eProbe.METHOD_ALTERNATE)
        }
        runCurrent()
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "retry_e2e_probe",
                address = "+33612345678",
                ok = true,
                budgetExhausted = true,
            ),
        )
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(
            Outcome.Success(ProbeResult.Sent(budgetExhausted = true)),
        )
    }

    @Test fun `each refusal code maps to its ProbeResult`() = runTest {
        val cases = mapOf(
            "unknown_conversation" to ProbeResult.Gated(ProbeGate.NoConversation),
            "not_one_to_one" to ProbeResult.Gated(ProbeGate.NotOneToOne),
            "invalid_address" to ProbeResult.Gated(ProbeGate.InvalidAddress),
            "blocked" to ProbeResult.Gated(ProbeGate.Blocked),
            "already_encrypted" to ProbeResult.Gated(ProbeGate.AlreadyEncrypted),
            "rate_limited" to ProbeResult.Gated(ProbeGate.BudgetExhausted),
            "discovery_off" to ProbeResult.Gated(ProbeGate.DiscoveryOff),
            "send_failed" to ProbeResult.SendFailed,
            "internal" to ProbeResult.SendFailed,
        )
        for ((code, expected) in cases) {
            val h = harness()
            val deferred = async { h.sender.retryE2eProbe(7L, "standard") }
            runCurrent()
            h.sender.onActionResult(
                SyncProtocol.ActionResult(
                    action = "retry_e2e_probe",
                    address = "+33612345678",
                    ok = false,
                    code = code,
                ),
            )
            advanceUntilIdle()

            assertThat(deferred.await()).isEqualTo(Outcome.Success(expected))
        }
    }

    @Test fun `retryE2eProbe fails locally without a frame for a group thread`() = runTest {
        val h = harness()
        coEvery { h.conversationDao.findById(8L) } returns ConversationEntity(
            id = 8L,
            threadId = null,
            addressesCsv = "+33612345678;+33687654321",
            displayName = null,
            hubConversationId = 8L,
            lastMessageAt = 1000L,
            lastMessagePreview = null,
        )

        val result = h.sender.retryE2eProbe(8L, "standard")

        assertThat(result).isEqualTo(
            Outcome.Failure(AppError.Validation(SyncProtocol.MessageFailed.NOT_ONE_TO_ONE)),
        )
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `retryE2eProbe fails locally without a frame for a gone conversation`() = runTest {
        val h = harness()
        coEvery { h.conversationDao.findById(9L) } returns null

        val result = h.sender.retryE2eProbe(9L, "standard")

        assertThat(result).isEqualTo(
            Outcome.Failure(AppError.Validation(SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION)),
        )
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `an offline retryE2eProbe fails fast without waiting`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.retryE2eProbe(7L, "standard")

        assertThat(result).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    @Test fun `a retryE2eProbe that hears nothing back times out`() = runTest {
        val h = harness()

        val deferred = async { h.sender.retryE2eProbe(7L, "standard") }
        runCurrent()
        advanceTimeBy(ClientActionSender.E2E_ACTION_TIMEOUT_MS + 1)
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.Network()))
    }

    @Test fun `a session end fails a pending retryE2eProbe offline`() = runTest {
        val h = harness()

        val deferred = async { h.sender.retryE2eProbe(7L, "standard") }
        runCurrent()
        h.sender.onSessionEnded()
        advanceUntilIdle()

        assertThat(deferred.await()).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }
}
