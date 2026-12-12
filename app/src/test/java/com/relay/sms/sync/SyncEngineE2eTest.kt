/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 42 — the engine's half of the E2E sync: the full
 * safety-number + notice sets ride after every snapshot, changes
 * on the phone push the full sets live, and a `set_e2e_verified`
 * / `retry_e2e_probe` from the desktop applies through the source
 * and answers with the address echoed. The phone is the source of
 * truth — the desktop replaces its own sets with the synced ones
 * wholesale.
 */
class SyncEngineE2eTest {

    @Test fun `a sync sends both E2E sets right after sync_complete`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.peersSnapshot = listOf(peer())
        e2e.noticesSnapshot = listOf(notice())
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("e2e_safety_numbers")
            assertThat(types).contains("e2e_notices")
            // Both sets ride after the snapshot, next to the
            // category mutes and the maps provider: sync_complete,
            // category_mutes, maps_provider, then the E2E sets
            // in order.
            val complete = types.indexOf("sync_complete")
            val mutes = types.indexOf("category_mutes")
            val maps = types.indexOf("maps_provider")
            val numbers = types.indexOf("e2e_safety_numbers")
            val notices = types.indexOf("e2e_notices")
            assertThat(mutes).isEqualTo(complete + 1)
            assertThat(maps).isEqualTo(mutes + 1)
            assertThat(numbers).isEqualTo(maps + 1)
            assertThat(notices).isEqualTo(numbers + 1)

            val numbersFrame = sent.first { it.frameType() == "e2e_safety_numbers" }.asObject()
            val peers = numbersFrame["peers"]!!.jsonArray.map { it.jsonObject }
            assertThat(peers).hasSize(1)
            assertThat(peers[0]["address"]?.jsonPrimitive?.content).isEqualTo(ALICE)
            assertThat(peers[0]["state"]?.jsonPrimitive?.content).isEqualTo("encrypted")
            assertThat(peers[0]["safety_number"]?.jsonPrimitive?.content).isEqualTo(NUMBER)
            assertThat(peers[0]["verified"]?.jsonPrimitive?.content).isEqualTo("false")

            val noticesFrame = sent.first { it.frameType() == "e2e_notices" }.asObject()
            val listed = noticesFrame["notices"]!!.jsonArray.map { it.jsonObject }
            assertThat(listed).hasSize(1)
            assertThat(listed[0]["id"]?.jsonPrimitive?.content).isEqualTo("12")
            assertThat(listed[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(listed[0]["kind"]?.jsonPrimitive?.content).isEqualTo("activated")
        }
    }

    @Test fun `a sync sends empty E2E sets when there is nothing to sync`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val numbers = sent.first { it.frameType() == "e2e_safety_numbers" }.asObject()
            assertThat(numbers["peers"]!!.jsonArray).isEmpty()
            val notices = sent.first { it.frameType() == "e2e_notices" }.asObject()
            assertThat(notices["notices"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a failed E2E read skips that frame but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.safetyNumbersError = IllegalStateException("keystore unhappy")
        e2e.noticesSnapshot = listOf(notice())
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).doesNotContain("e2e_safety_numbers")
            // The notices read succeeded, so its frame still rides.
            assertThat(types).contains("e2e_notices")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    @Test fun `a session without an E2E source sends no E2E frames`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).doesNotContain("e2e_safety_numbers")
            assertThat(types).doesNotContain("e2e_notices")
        }
    }

    // -- Round 71: presence_snapshot ------------------------------------

    @Test fun `a sync sends the presence snapshot after the E2E sets`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.peersSnapshot = listOf(peer())
        e2e.noticesSnapshot = listOf(notice())
        e2e.presenceEntries = listOf(
            SyncedPresenceEntry(conversationId = "123", lastSeen = 1_732_800_000_000L),
            SyncedPresenceEntry(conversationId = "124", lastSeen = 1_732_800_000_100L),
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("presence_snapshot")
            // The snapshot rides after the E2E sets, and the
            // Encryption settings ride after it, then the
            // display settings, then the vault PIN state, then
            // the own profile and the
            // peer profiles, then the scheduled snapshot —
            // the custom categories and then the filter rules
            // stay the last post-snapshot frames.
            val numbers = types.indexOf("e2e_safety_numbers")
            val notices = types.indexOf("e2e_notices")
            val snapshot = types.indexOf("presence_snapshot")
            val settings = types.indexOf("encryption_settings")
            val display = types.indexOf("display_settings")
            val vaultPin = types.indexOf("vault_pin")
            val ownProfile = types.indexOf("own_profile")
            val peerProfiles = types.indexOf("peer_profiles")
            val entitlement = types.indexOf("license_entitlement")
            val scheduled = types.indexOf("scheduled_messages")
            val categories = types.indexOf("custom_categories")
            val filters = types.indexOf("custom_filters")
            assertThat(notices).isEqualTo(numbers + 1)
            assertThat(snapshot).isEqualTo(notices + 1)
            assertThat(settings).isEqualTo(snapshot + 1)
            assertThat(display).isEqualTo(settings + 1)
            assertThat(vaultPin).isEqualTo(display + 1)
            assertThat(entitlement).isEqualTo(vaultPin + 1)
            assertThat(ownProfile).isEqualTo(entitlement + 1)
            assertThat(peerProfiles).isEqualTo(ownProfile + 1)
            assertThat(scheduled).isEqualTo(peerProfiles + 1)
            assertThat(categories).isEqualTo(scheduled + 1)
            assertThat(filters).isEqualTo(categories + 1)

            val frame = sent.first { it.frameType() == "presence_snapshot" }.asObject()
            val entries = frame["entries"]!!.jsonArray.map { it.jsonObject }
            assertThat(entries).hasSize(2)
            assertThat(entries[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(entries[0]["last_seen"]?.jsonPrimitive?.content)
                .isEqualTo("1732800000000")
            assertThat(entries[1]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("124")
            assertThat(entries[1]["last_seen"]?.jsonPrimitive?.content)
                .isEqualTo("1732800000100")
        }
    }

    @Test fun `a sync sends an empty presence snapshot when the phone has no last-seen`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            // An empty snapshot is a real state — the receiver
            // clears its map — so the frame still goes out.
            val frame = sent.first { it.frameType() == "presence_snapshot" }.asObject()
            assertThat(frame["entries"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a failed presence read skips that frame but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.presenceSnapshotError = IllegalStateException("store unreadable")
        e2e.noticesSnapshot = listOf(notice())
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).contains("custom_categories")
            assertThat(types).doesNotContain("presence_snapshot")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    @Test fun `a session without an E2E source sends no presence snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("presence_snapshot")
        }
    }

    @Test fun `a peer change on the phone pushes the full set`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(e2e.peersFlow.tryEmit(listOf(peer()))).isTrue()
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("e2e_safety_numbers")
            val peers = sent.first().asObject()["peers"]!!.jsonArray.map { it.jsonObject }
            assertThat(peers[0]["address"]?.jsonPrimitive?.content).isEqualTo(ALICE)
        }
    }

    @Test fun `a notice change on the phone pushes the full set`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(e2e.noticesFlow.tryEmit(listOf(notice()))).isTrue()
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("e2e_notices")
        }
    }

    @Test fun `re-emitting an unchanged E2E set sends nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            assertThat(e2e.peersFlow.tryEmit(listOf(peer()))).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(1)

            // An equal set, re-emitted (an unrelated peer-table
            // write re-emits the flow upstream) — the collector
            // dedupes it.
            assertThat(e2e.peersFlow.tryEmit(listOf(peer()))).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(1)

            assertThat(e2e.noticesFlow.tryEmit(listOf(notice()))).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(2)
            assertThat(e2e.noticesFlow.tryEmit(listOf(notice()))).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(2)
        }
    }

    @Test fun `set_e2e_verified applies, answers with the address echo, and broadcasts the updated set`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.peersFlow.tryEmit(listOf(peer()))
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            engine.onSetE2eVerified(SyncProtocol.SetE2eVerified(address = ALICE, verified = true))
            advanceUntilIdle()
            assertThat(e2e.verifiedSets).containsExactly(ALICE to true)

            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_e2e_verified")
            assertThat(result["address"]?.jsonPrimitive?.content).isEqualTo(ALICE)
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(result.containsKey("conversation_id")).isFalse()

            // The apply updated the peers flow, so the collector
            // broadcast the updated set back to this session.
            val numbers = sent.first { it.frameType() == "e2e_safety_numbers" }.asObject()
            val peers = numbers["peers"]!!.jsonArray.map { it.jsonObject }
            assertThat(peers[0]["verified"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a refused set_e2e_verified answers ok false and broadcasts nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.verifiedResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The flag could not be updated.",
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onSetE2eVerified(SyncProtocol.SetE2eVerified(address = ALICE, verified = true))
            advanceUntilIdle()
            assertThat(e2e.verifiedSets).containsExactly(ALICE to true)
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("internal")
            assertThat(sent.map { it.frameType() }).doesNotContain("e2e_safety_numbers")
        }
    }

    @Test fun `retry_e2e_probe runs the probe and answers with the address echo`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onRetryE2eProbe(SyncProtocol.RetryE2eProbe(address = ALICE))
            advanceUntilIdle()
            assertThat(e2e.probeRetries).containsExactly(ALICE to null)
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("retry_e2e_probe")
            assertThat(result["address"]?.jsonPrimitive?.content).isEqualTo(ALICE)
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            // No budget spent on the last slot: the field is absent.
            assertThat(result["budget_exhausted"]).isNull()
        }
    }

    @Test fun `retry_e2e_probe passes the method through to the source`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onRetryE2eProbe(
                SyncProtocol.RetryE2eProbe(address = ALICE, method = "alternate"),
            )
            advanceUntilIdle()
            assertThat(e2e.probeRetries).containsExactly(ALICE to "alternate")
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a retry that spent the last budget slot answers budget_exhausted`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.probeResult = ActionResult(ok = true, budgetExhausted = true)
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onRetryE2eProbe(SyncProtocol.RetryE2eProbe(address = ALICE))
            advanceUntilIdle()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(result["budget_exhausted"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a failed retry_e2e_probe answers ok false with the source code`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.probeResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onRetryE2eProbe(SyncProtocol.RetryE2eProbe(address = ALICE))
            advanceUntilIdle()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("unknown_conversation")
            assertThat(result["address"]?.jsonPrimitive?.content).isEqualTo(ALICE)
        }
    }

    @Test fun `E2E commands without an E2E source answer ok false`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onSetE2eVerified(SyncProtocol.SetE2eVerified(address = ALICE, verified = true))
            engine.onRetryE2eProbe(SyncProtocol.RetryE2eProbe(address = ALICE))
            advanceUntilIdle()
            val results = sent.filter { it.frameType() == "action_result" }.map { it.asObject() }
            assertThat(results).hasSize(2)
            assertThat(results.map { it["action"]?.jsonPrimitive?.content })
                .containsExactly("set_e2e_verified", "retry_e2e_probe")
            assertThat(results.map { it["ok"]?.jsonPrimitive?.content })
                .containsExactly("false", "false")
            assertThat(results.map { it["code"]?.jsonPrimitive?.content })
                .containsExactly("internal", "internal")
        }
    }
}
