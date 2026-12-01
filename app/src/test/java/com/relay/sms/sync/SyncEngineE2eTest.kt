/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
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

    /** A controllable [E2eSyncSource] for engine tests, mirroring [FakeSyncMessageSource]. */
    private class FakeE2eSyncSource : E2eSyncSource {
        val peersFlow = MutableSharedFlow<List<SyncedE2ePeer>>(replay = 1)
        val noticesFlow = MutableSharedFlow<List<SyncedE2eNotice>>(replay = 1)

        /** What [safetyNumbers] answers. */
        var peersSnapshot: List<SyncedE2ePeer> = emptyList()

        /** What [notices] answers. */
        var noticesSnapshot: List<SyncedE2eNotice> = emptyList()

        /** When set, [safetyNumbers] throws this instead of answering. */
        var safetyNumbersError: Throwable? = null

        /** When set, [notices] throws this instead of answering. */
        var noticesError: Throwable? = null

        init {
            peersFlow.tryEmit(emptyList())
            noticesFlow.tryEmit(emptyList())
        }

        override suspend fun safetyNumbers(): List<SyncedE2ePeer> {
            safetyNumbersError?.let { throw it }
            return peersSnapshot
        }

        override fun observeSafetyNumbers(): Flow<List<SyncedE2ePeer>> = peersFlow

        override suspend fun notices(): List<SyncedE2eNotice> {
            noticesError?.let { throw it }
            return noticesSnapshot
        }

        override fun observeNotices(): Flow<List<SyncedE2eNotice>> = noticesFlow

        // Round 71 — the presence snapshot: the engine sends it
        // after every sync, next to the E2E sets.
        /** What [presenceSnapshot] answers. */
        var presenceEntries: List<SyncedPresenceEntry> = emptyList()

        /** When set, [presenceSnapshot] throws this instead of answering. */
        var presenceSnapshotError: Throwable? = null

        override suspend fun presenceSnapshot(): List<SyncedPresenceEntry> {
            presenceSnapshotError?.let { throw it }
            return presenceEntries
        }

        val verifiedSets = mutableListOf<Pair<String, Boolean>>()
        var verifiedResult: ActionResult = ActionResult(ok = true)

        override suspend fun setVerified(address: String, verified: Boolean): ActionResult {
            verifiedSets += address to verified
            if (verifiedResult.ok) {
                val current = peersFlow.replayCache.firstOrNull().orEmpty()
                val updated = current.map {
                    if (it.address == address) it.copy(verified = verified) else it
                }
                // A verified-set for an unknown peer creates the
                // row (like the real glue) — the flow gains a peer.
                val next = if (current.any { it.address == address }) {
                    updated
                } else {
                    updated + SyncedE2ePeer(address, "unknown", null, verified)
                }
                peersFlow.tryEmit(next)
            }
            return verifiedResult
        }

        val probeRetries = mutableListOf<Pair<String, String?>>()
        var probeResult: ActionResult = ActionResult(ok = true)

        override suspend fun retryProbe(address: String, method: String?): ActionResult {
            probeRetries += address to method
            return probeResult
        }

        // Round 69 — the desktop's read receipt: the engine
        // forwards `send_read_receipt` here, and answers nothing.
        val readReceipts = mutableListOf<Pair<Long, Long>>()
        var readReceiptResult: Boolean = true

        override suspend fun sendReadReceipt(conversationId: Long, readUpToMs: Long): Boolean {
            readReceipts += conversationId to readUpToMs
            return readReceiptResult
        }

        // Round 73 — a linked device's group read receipt: the
        // engine forwards `send_group_read_receipt` here, and
        // answers nothing.
        val groupReadReceipts = mutableListOf<Pair<Long, Long>>()
        var groupReadReceiptResult: Boolean = true

        override suspend fun sendGroupReadReceipt(conversationId: Long, readUpToMs: Long): Boolean {
            groupReadReceipts += conversationId to readUpToMs
            return groupReadReceiptResult
        }

        // Round 70 — the desktop's typing state: the engine
        // forwards `send_typing` here, and answers nothing.
        val typings = mutableListOf<Pair<Long, Boolean>>()
        var typingResult: Boolean = true

        override suspend fun sendTyping(conversationId: Long, typing: Boolean): Boolean {
            typings += conversationId to typing
            return typingResult
        }

        // Round 71 — a linked device's group rename: the engine
        // forwards `rename_conversation` here, and answers nothing.
        val renames = mutableListOf<Pair<Long, String?>>()
        var renameResult: Boolean = true

        override suspend fun renameGroup(conversationId: Long, name: String?): Boolean {
            renames += conversationId to name
            return renameResult
        }

        // Round 72 — the tablet's viewing state: the engine
        // forwards `send_presence` here, and answers nothing.
        val presences = mutableListOf<Pair<Long, Boolean>>()
        var presenceResult: Boolean = true

        override suspend fun sendPresence(conversationId: Long, viewing: Boolean): Boolean {
            presences += conversationId to viewing
            return presenceResult
        }

        // Round 73 — the Encryption settings: the engine sends
        // them after every sync, pushes them live on change, and
        // applies `set_encryption_setting` through here.
        val encryptionSettingsFlow =
            MutableSharedFlow<SyncProtocol.EncryptionSettings>(replay = 1)

        /** What [encryptionSettings] answers (null = unreadable, the frame is skipped). */
        var encryptionSettingsSnapshot: SyncProtocol.EncryptionSettings? =
            SyncProtocol.EncryptionSettings(
                autoDiscover = false,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = true,
            )

        init {
            encryptionSettingsFlow.tryEmit(
                SyncProtocol.EncryptionSettings(
                    autoDiscover = false,
                    typingIndicators = true,
                    presenceIndicators = true,
                    readReceipts = true,
                ),
            )
        }

        override suspend fun encryptionSettings(): SyncProtocol.EncryptionSettings? =
            encryptionSettingsSnapshot

        override fun observeEncryptionSettings(): Flow<SyncProtocol.EncryptionSettings> =
            encryptionSettingsFlow

        val encryptionSettingSets = mutableListOf<Pair<String, Boolean>>()
        var encryptionSettingResult: ActionResult = ActionResult(ok = true)

        override suspend fun setEncryptionSetting(setting: String, value: Boolean): ActionResult {
            encryptionSettingSets += setting to value
            if (encryptionSettingResult.ok) {
                encryptionSettingsFlow.tryEmit(
                    (encryptionSettingsSnapshot ?: SyncProtocol.EncryptionSettings(
                        autoDiscover = false,
                        typingIndicators = true,
                        presenceIndicators = true,
                        readReceipts = true,
                    )).let { current ->
                        when (setting) {
                            "auto_discover_relay_contacts" -> current.copy(autoDiscover = value)
                            "typing_indicators" -> current.copy(typingIndicators = value)
                            "presence_indicators" -> current.copy(presenceIndicators = value)
                            "read_receipts" -> current.copy(readReceipts = value)
                            else -> current
                        }
                    },
                )
            }
            return encryptionSettingResult
        }

        // Round 48 — media-key arrivals: the engine re-pushes
        // the owning conversation when a key lands.
        val mediaKeyArrivals = MutableSharedFlow<String>(replay = 1)

        /** What [conversationForMediaKey] answers per file id (null = no part yet). */
        val mediaKeyConversations = mutableMapOf<String, Long?>()

        override fun observeMediaKeyArrivals(): Flow<String> = mediaKeyArrivals

        override suspend fun conversationForMediaKey(fileId: String): Long? =
            mediaKeyConversations[fileId]
    }

    private companion object {
        const val ALICE = "+33612345678"
        const val NUMBER = "12345 67890 12345 67890 12345 67890 " +
            "12345 67890 12345 67890 12345 67890"

        fun peer(
            address: String = ALICE,
            state: String = "encrypted",
            safetyNumber: String? = NUMBER,
            verified: Boolean = false,
        ) = SyncedE2ePeer(address, state, safetyNumber, verified)

        fun notice(
            id: String = "12",
            conversationId: String = "123",
            kind: String = "activated",
            date: Long = 1_793_000_000_000L,
        ) = SyncedE2eNotice(id, conversationId, kind, date)
    }

    private suspend fun TestScope.runEngineWithE2e(
        source: FakeSyncMessageSource,
        e2e: E2eSyncSource?,
        block: suspend TestScope.(SyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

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
            // scheduled snapshot — the custom categories stay the
            // last post-snapshot frame.
            val numbers = types.indexOf("e2e_safety_numbers")
            val notices = types.indexOf("e2e_notices")
            val snapshot = types.indexOf("presence_snapshot")
            val settings = types.indexOf("encryption_settings")
            val scheduled = types.indexOf("scheduled_messages")
            val categories = types.indexOf("custom_categories")
            assertThat(notices).isEqualTo(numbers + 1)
            assertThat(snapshot).isEqualTo(notices + 1)
            assertThat(settings).isEqualTo(snapshot + 1)
            assertThat(scheduled).isEqualTo(settings + 1)
            assertThat(categories).isEqualTo(scheduled + 1)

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

    // ---- Round 48 — media-key arrivals re-push the conversation ----

    @Test fun `a media key arrival pushes the newly decryptable message`() = runTest {
        val source = FakeSyncMessageSource()
        // The message was withheld while pending (never pushed);
        // the fake now answers it from `messagesAfter`, as the
        // real source's re-inclusion does once the key lands.
        // Seeded by direct map assignment, NOT `store()`: `store`
        // raises `maxId`, which would lift the engine's live
        // baseline past the message — the withheld message sits
        // BELOW the baseline by construction.
        source.messagesByConversation[11L] = mutableListOf(sampleMessage(id = 5, conversationId = 11))
        val e2e = FakeE2eSyncSource()
        e2e.mediaKeyConversations["0123456789abcdef"] = 11L
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(e2e.mediaKeyArrivals.tryEmit("0123456789abcdef")).isTrue()
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() }).containsExactly("message_new")
            val pushed = sent.first().asObject()
            assertThat(pushed["message"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                .isEqualTo("5")
        }
    }

    @Test fun `a media key arrival with no part yet pushes nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.mediaKeyConversations["0123456789abcdef"] = null
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            assertThat(e2e.mediaKeyArrivals.tryEmit("0123456789abcdef")).isTrue()
            advanceUntilIdle()

            assertThat(sent).isEmpty()
        }
    }

    @Test fun `a media key that arrived before start still pushes on start`() = runTest {
        val source = FakeSyncMessageSource()
        // Direct map assignment, NOT `store()` — see the test
        // above: the withheld message sits below the baseline.
        source.messagesByConversation[11L] = mutableListOf(sampleMessage(id = 5, conversationId = 11))
        val e2e = FakeE2eSyncSource()
        e2e.mediaKeyConversations["0123456789abcdef"] = 11L
        // Emitted before the engine starts: the replay-1 flow
        // hands it to the collector on subscribe.
        assertThat(e2e.mediaKeyArrivals.tryEmit("0123456789abcdef")).isTrue()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() }).containsExactly("message_new")
        }
    }

    // -- Round 69: send_read_receipt -------------------------------------

    @Test fun `send_read_receipt forwards to the source and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendReadReceipt(
                SyncProtocol.SendReadReceipt(conversationId = "11", readUpToMs = 1_800_000_000_000L),
            )
            advanceUntilIdle()

            assertThat(e2e.readReceipts).containsExactly(11L to 1_800_000_000_000L)
            // Fire-and-forget: no reply frame of any kind.
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_read_receipt with a non-numeric conversation id calls nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendReadReceipt(
                SyncProtocol.SendReadReceipt(conversationId = "not-an-id", readUpToMs = 1_800_000_000_000L),
            )
            advanceUntilIdle()

            assertThat(e2e.readReceipts).isEmpty()
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_read_receipt without an E2E source is dropped silently`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSendReadReceipt(
                SyncProtocol.SendReadReceipt(conversationId = "11", readUpToMs = 1_800_000_000_000L),
            )
            advanceUntilIdle()

            assertThat(sent).isEmpty()
        }
    }

    // -- Round 70: send_typing ------------------------------------------

    @Test fun `send_typing forwards to the source and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendTyping(
                SyncProtocol.SendTyping(conversationId = "11", typing = true),
            )
            advanceUntilIdle()

            assertThat(e2e.typings).containsExactly(11L to true)
            // Fire-and-forget: no reply frame of any kind.
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_typing forwards the STOP as well`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendTyping(
                SyncProtocol.SendTyping(conversationId = "11", typing = false),
            )
            advanceUntilIdle()

            assertThat(e2e.typings).containsExactly(11L to false)
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_typing with a non-numeric conversation id calls nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendTyping(
                SyncProtocol.SendTyping(conversationId = "not-an-id", typing = true),
            )
            advanceUntilIdle()

            assertThat(e2e.typings).isEmpty()
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_typing without an E2E source is dropped silently`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSendTyping(
                SyncProtocol.SendTyping(conversationId = "11", typing = true),
            )
            advanceUntilIdle()

            assertThat(sent).isEmpty()
        }
    }

    // -- Round 72: send_presence --------------------------------------

    @Test fun `send_presence forwards to the source and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendPresence(
                SyncProtocol.SendPresence(
                    conversationId = "11",
                    viewing = true,
                    t = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()

            assertThat(e2e.presences).containsExactly(11L to true)
            // Fire-and-forget: no reply frame of any kind.
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_presence forwards the STOP as well`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendPresence(
                SyncProtocol.SendPresence(conversationId = "11", viewing = false),
            )
            advanceUntilIdle()

            assertThat(e2e.presences).containsExactly(11L to false)
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_presence with a non-numeric conversation id calls nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendPresence(
                SyncProtocol.SendPresence(conversationId = "not-an-id", viewing = true),
            )
            advanceUntilIdle()

            assertThat(e2e.presences).isEmpty()
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_presence without an E2E source is dropped silently`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSendPresence(
                SyncProtocol.SendPresence(conversationId = "11", viewing = true),
            )
            advanceUntilIdle()

            assertThat(sent).isEmpty()
        }
    }

    // -- Round 73: send_group_read_receipt ------------------------------

    @Test fun `send_group_read_receipt forwards to the source and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendGroupReadReceipt(
                SyncProtocol.SendGroupReadReceipt(
                    conversationId = "11",
                    readUpToMs = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()

            assertThat(e2e.groupReadReceipts).containsExactly(11L to 1_800_000_000_000L)
            // Fire-and-forget: no reply frame of any kind.
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_group_read_receipt with a non-numeric conversation id calls nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSendGroupReadReceipt(
                SyncProtocol.SendGroupReadReceipt(
                    conversationId = "not-an-id",
                    readUpToMs = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()

            assertThat(e2e.groupReadReceipts).isEmpty()
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `send_group_read_receipt without an E2E source is dropped silently`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSendGroupReadReceipt(
                SyncProtocol.SendGroupReadReceipt(
                    conversationId = "11",
                    readUpToMs = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()

            assertThat(sent).isEmpty()
        }
    }

    // -- Round 73: encryption_settings + set_encryption_setting --------

    @Test fun `a sync sends the encryption settings after the presence snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.encryptionSettingsSnapshot = SyncProtocol.EncryptionSettings(
            autoDiscover = true,
            typingIndicators = false,
            presenceIndicators = true,
            readReceipts = false,
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()

            val frame = sent.first { it.frameType() == "encryption_settings" }.asObject()
            assertThat(frame["auto_discover_relay_contacts"]?.jsonPrimitive?.content)
                .isEqualTo("true")
            assertThat(frame["typing_indicators"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(frame["presence_indicators"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(frame["read_receipts"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    @Test fun `an unreadable encryption settings read skips that frame but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.encryptionSettingsSnapshot = null
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).doesNotContain("encryption_settings")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    @Test fun `a session without an E2E source sends no encryption settings`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("encryption_settings")
        }
    }

    @Test fun `an encryption toggle change on the phone pushes the full set`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(
                e2e.encryptionSettingsFlow.tryEmit(
                    SyncProtocol.EncryptionSettings(
                        autoDiscover = false,
                        typingIndicators = true,
                        presenceIndicators = true,
                        readReceipts = false,
                    ),
                ),
            ).isTrue()
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("encryption_settings")
            val frame = sent.first().asObject()
            assertThat(frame["read_receipts"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    @Test fun `set_encryption_setting applies and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSetEncryptionSetting(
                SyncProtocol.SetEncryptionSetting(setting = "read_receipts", value = false),
            )
            advanceUntilIdle()

            assertThat(e2e.encryptionSettingSets).containsExactly("read_receipts" to false)
            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_encryption_setting")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a refused set_encryption_setting answers ok false`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.encryptionSettingResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_SETTING,
            message = "Unknown encryption setting.",
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSetEncryptionSetting(
                SyncProtocol.SetEncryptionSetting(setting = "carrier_pigeon", value = true),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("unknown_setting")
        }
    }

    @Test fun `set_encryption_setting without an E2E source answers internal`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSetEncryptionSetting(
                SyncProtocol.SetEncryptionSetting(setting = "read_receipts", value = false),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("internal")
        }
    }
}
