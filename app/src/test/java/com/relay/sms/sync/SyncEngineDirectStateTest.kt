/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Direct-state sync (2026-12-29) — the engine's half: the
 * snapshot names every known peer after a sync, live changes
 * push only the changed peer, a peer leaving the set is
 * tombstoned, and `direct_retry` answers `action_result`
 * with the conversation id and address echoed.
 */
class SyncEngineDirectStateTest {

    private class FakeDirectStateSource : DirectStateSyncSource {
        val states = MutableStateFlow<List<SyncProtocol.DirectState>>(
            emptyList(),
        )
        var retryResult = ActionResult(ok = true)
        val retries = mutableListOf<Pair<Long, String>>()

        override suspend fun directStates(): List<SyncProtocol.DirectState> =
            states.value

        override fun observeDirectStates(): Flow<List<SyncProtocol.DirectState>> = states

        override suspend fun retryDirect(
            conversationId: Long,
            address: String,
        ): ActionResult {
            retries += conversationId to address
            return retryResult
        }
    }

    private fun state(
        conversationId: String = "123",
        state: String = SyncProtocol.DirectState.CONNECTED,
        directEnabled: Boolean = true,
    ) = SyncProtocol.DirectState(
        conversationId = conversationId,
        address = ALICE,
        state = state,
        retryAfterSeconds = null,
        directEnabled = directEnabled,
    )

    private suspend fun TestScope.runEngineWithDirect(
        direct: DirectStateSyncSource?,
        block: suspend TestScope.(SyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val engine = SyncEngine(
            FakeSyncMessageSource(),
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            directStateSource = direct,
        )
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test
    fun `a sync sends one direct_state per known peer after presence`() =
        runTest {
            val direct = FakeDirectStateSource()
            direct.states.value = listOf(state())
            runEngineWithDirect(direct) { engine, sent ->
                engine.start()
                engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
                advanceUntilIdle()
                val frames = sent.filter { it.frameType() == "direct_state" }
                assertThat(frames).hasSize(1)
                val frame = frames.first().asObject()
                assertThat(frame["conversation_id"]?.jsonPrimitive?.content)
                    .isEqualTo("123")
                assertThat(frame["address"]?.jsonPrimitive?.content)
                    .isEqualTo(ALICE)
                assertThat(frame["state"]?.jsonPrimitive?.content)
                    .isEqualTo("connected")
                assertThat(frame["direct_enabled"]?.jsonPrimitive?.content)
                    .isEqualTo("true")
            }
        }

    @Test
    fun `live changes push the changed peer and tombstone a departed one`() =
        runTest {
            val direct = FakeDirectStateSource()
            direct.states.value = listOf(state())
            runEngineWithDirect(direct) { engine, sent ->
                engine.start()
                engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
                advanceUntilIdle()
                sent.clear()

                // Same set again: nothing crosses the link.
                direct.states.value = listOf(state())
                advanceUntilIdle()
                assertThat(
                    sent.filter { it.frameType() == "direct_state" },
                ).isEmpty()

                direct.states.value = listOf(
                    state(state = SyncProtocol.DirectState.CONNECTING),
                )
                advanceUntilIdle()
                var frames = sent.filter { it.frameType() == "direct_state" }
                assertThat(frames).hasSize(1)
                assertThat(
                    frames.first().asObject()["state"]
                        ?.jsonPrimitive?.content,
                ).isEqualTo("connecting")
                sent.clear()

                // The peer leaves the set: a direct_enabled
                // false tombstone hides the row.
                direct.states.value = emptyList()
                advanceUntilIdle()
                frames = sent.filter { it.frameType() == "direct_state" }
                assertThat(frames).hasSize(1)
                val tombstone = frames.first().asObject()
                assertThat(tombstone["state"]?.jsonPrimitive?.content)
                    .isEqualTo("not_connected")
                assertThat(
                    tombstone["direct_enabled"]?.jsonPrimitive?.content,
                ).isEqualTo("false")
            }
        }

    @Test
    fun `direct_retry answers action_result with ids echoed`() = runTest {
        val direct = FakeDirectStateSource()
        runEngineWithDirect(direct) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            engine.onDirectRetry(
                SyncProtocol.DirectRetry(
                    conversationId = "123",
                    address = ALICE,
                ),
            )
            advanceUntilIdle()
            assertThat(direct.retries).containsExactly(123L to ALICE)
            val result = sent.first { it.frameType() == "action_result" }
                .asObject()
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("direct_retry")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content)
                .isEqualTo("123")
            assertThat(result["address"]?.jsonPrimitive?.content)
                .isEqualTo(ALICE)
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test
    fun `no direct source sends nothing and retry answers ok false`() =
        runTest {
            runEngineWithDirect(null) { engine, sent ->
                engine.start()
                engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
                engine.onDirectRetry(
                    SyncProtocol.DirectRetry(
                        conversationId = "123",
                        address = ALICE,
                    ),
                )
                advanceUntilIdle()
                assertThat(
                    sent.filter { it.frameType() == "direct_state" },
                ).isEmpty()
                val result = sent.first { it.frameType() == "action_result" }
                    .asObject()
                assertThat(result["ok"]?.jsonPrimitive?.content)
                    .isEqualTo("false")
                assertThat(result["code"]?.jsonPrimitive?.content)
                    .isEqualTo("internal")
            }
        }
}
