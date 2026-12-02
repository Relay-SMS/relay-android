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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 73 CI fix — split out of [SyncEngineE2eTest]: the engine's send paths
 * (media-key arrivals, `send_read_receipt`, `send_typing`, `send_presence`,
 * `send_group_read_receipt`) and the encryption-settings sync. The shared fake
 * lives in [FakeE2eSyncSource].
 */
class SyncEngineE2eSendTest {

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

    // -- Display-settings sync: display_settings + set_display_setting --------

    @Test fun `a sync sends the display settings after encryption and before custom categories`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.displaySettingsSnapshot = SyncProtocol.DisplaySettings(
            showAvatars = false,
            showCategories = true,
            previewLines = 1,
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()

            val types = sent.map { it.frameType() }
            assertThat(types).contains("display_settings")
            assertThat(types.indexOf("display_settings"))
                .isGreaterThan(types.indexOf("encryption_settings"))
            assertThat(types.indexOf("display_settings"))
                .isLessThan(types.indexOf("custom_categories"))
            val frame = sent.first { it.frameType() == "display_settings" }.asObject()
            assertThat(frame["show_avatars"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(frame["show_categories"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(frame["preview_lines"]?.jsonPrimitive?.content).isEqualTo("1")
        }
    }

    @Test fun `an unreadable display settings read skips that frame but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val e2e = FakeE2eSyncSource()
        e2e.displaySettingsSnapshot = null
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).doesNotContain("display_settings")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    @Test fun `a session without an E2E source sends no display settings`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("display_settings")
        }
    }

    @Test fun `a display change on the phone pushes the full set`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(
                e2e.displaySettingsFlow.tryEmit(
                    SyncProtocol.DisplaySettings(
                        showAvatars = true,
                        showCategories = false,
                        previewLines = 1,
                    ),
                ),
            ).isTrue()
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("display_settings")
            val frame = sent.first().asObject()
            assertThat(frame["show_categories"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(frame["preview_lines"]?.jsonPrimitive?.content).isEqualTo("1")
        }
    }

    @Test fun `set_display_setting applies a toggle and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
            )
            advanceUntilIdle()

            assertThat(e2e.displaySettingSets)
                .containsExactly("show_avatars" to JsonPrimitive(false))
            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_display_setting")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `set_display_setting applies preview_lines and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forPreviewLines(1),
            )
            advanceUntilIdle()

            assertThat(e2e.displaySettingSets)
                .containsExactly("preview_lines" to JsonPrimitive(1))
            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a refused set_display_setting answers ok false`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = FakeE2eSyncSource()
        e2e.displaySettingResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_SETTING,
            message = "Unknown display setting.",
        )
        runEngineWithE2e(source, e2e) { engine, sent ->
            engine.onSetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("carrier_pigeon", true),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val result = sent.first().asObject()
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("unknown_setting")
        }
    }

    @Test fun `set_display_setting without an E2E source answers internal`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithE2e(source, null) { engine, sent ->
            engine.onSetDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_avatars", false),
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
