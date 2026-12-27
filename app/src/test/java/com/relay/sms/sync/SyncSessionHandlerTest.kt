/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.sync.calls.DialOutcome
import com.relay.sms.sync.calls.EndCallOutcome
import com.relay.sms.sync.calls.FakeCallDialer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.jupiter.api.Test
import java.security.SecureRandom
import java.util.Base64

/**
 * Slice 1 — the auth + heartbeat state machine, driven without a
 * socket: the fake lookup holds one linked device with a real Ed25519
 * keypair, and the harness records every outbound frame and close.
 * This is the contract the desktop speaks against, so every rejection
 * path is pinned here: the reason string AND the close.
 */
class SyncSessionHandlerTest {

    private val privateKey = Ed25519PrivateKeyParameters(SecureRandom())
    private val publicKeyB64 = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(privateKey.generatePublicKey().encoded)
    private val device = LinkedDevice(
        deviceId = DEVICE_ID,
        kind = DeviceKind.DESKTOP,
        displayName = "Kristin's MacBook",
        publicKeyBase64Url = publicKeyB64,
        linkedAt = 0L,
    )

    /** One handler plus the frames it sent and the closes it asked for. */
    private class Harness(
        devices: Map<String, LinkedDevice>,
        engine: SyncEngine? = null,
        val sent: MutableList<String> = mutableListOf(),
    ) {
        val lookup = FakeLookup(devices)
        val closes = mutableListOf<String>()
        val handler = SyncSessionHandler(
            lookup = lookup,
            hubId = HUB_ID,
            hubName = HUB_NAME,
            send = { sent += it },
            close = { closes += it },
            engine = engine,
        )

        /** The reason of the last `auth_failed` frame, or null. */
        fun lastAuthFailedReason(): String? {
            val obj = Json.parseToJsonElement(sent.last()).jsonObject
            if (obj["type"]?.jsonPrimitive?.content != "auth_failed") return null
            return obj["reason"]?.jsonPrimitive?.content
        }
    }

    private class FakeLookup(private val devices: Map<String, LinkedDevice>) :
        LinkedDeviceLookup {
        val touched = mutableListOf<String>()
        override suspend fun findDevice(deviceId: String) = devices[deviceId]
        override suspend fun touchLastSeen(deviceId: String, nowMs: Long) {
            touched += deviceId
        }
    }

    @Test fun `happy path authenticates and answers auth_ok`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(helloJson())
        assertThat(harness.sent).hasSize(1)
        assertThat(harness.closes).isEmpty()

        harness.handler.onText(authJson(harness.challengeBytes()))
        assertThat(harness.handler.isAuthenticated).isTrue()
        assertThat(harness.handler.deviceId).isEqualTo(DEVICE_ID)
        assertThat(harness.lookup.touched).contains(DEVICE_ID)
        val ok = Json.parseToJsonElement(harness.sent.last()).jsonObject
        assertThat(ok["type"]?.jsonPrimitive?.content).isEqualTo("auth_ok")
        assertThat(ok["hub_id"]?.jsonPrimitive?.content).isEqualTo(HUB_ID)
        assertThat(ok["hub_name"]?.jsonPrimitive?.content).isEqualTo(HUB_NAME)
        assertThat(harness.closes).isEmpty()
    }

    @Test fun `auth before hello fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(authJson(ByteArray(32)))
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
        assertThat(harness.handler.isAuthenticated).isFalse()
    }

    @Test fun `auth for a different device than hello fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(helloJson())
        val other = "123e4567-e89b-12d3-a456-426614174001"
        harness.handler.onText(authJson(harness.challengeBytes(), deviceId = other))
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `unknown device fails with unknown_device and closes`() = runTest {
        val harness = Harness(emptyMap())
        harness.handler.onText(helloJson())
        harness.handler.onText(authJson(harness.challengeBytes()))
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.UNKNOWN_DEVICE)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `bad signature fails with bad_signature and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(helloJson())
        val wrongKey = Ed25519PrivateKeyParameters(SecureRandom())
        harness.handler.onText(authJson(harness.challengeBytes(), key = wrongKey))
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.BAD_SIGNATURE)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `hello with a wrong protocol version fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            SyncProtocol.encodeHello(
                SyncProtocol.Hello(protocol = 99, deviceId = DEVICE_ID, kind = "desktop", name = "X"),
            ),
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `a second hello fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(helloJson())
        harness.handler.onText(helloJson())
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `ping before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(SyncProtocol.encodePing(SyncProtocol.Ping(t = 1L)))
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `ping after auth answers pong echoing t`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.onText(SyncProtocol.encodePing(SyncProtocol.Ping(t = 4242L)))
        assertThat(SyncProtocol.parse(harness.sent.last()))
            .isEqualTo(SyncProtocol.Parsed.Pong(SyncProtocol.Ping(t = 4242L)))
        assertThat(harness.lookup.touched).contains(DEVICE_ID)
        assertThat(harness.closes).isEmpty()
    }

    @Test fun `sync_request before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"sync_request","mode":"full"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `messages_request before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"messages_request","conversation_id":"1"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `sync_request after auth without an engine answers error and stays open`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.onText("""{"type":"sync_request","mode":"full"}""")
        val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
        assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        assertThat(harness.closes).isEmpty()
        assertThat(harness.handler.isAuthenticated).isTrue()
    }

    @Test fun `sync_request after auth dispatches to the engine`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1))
        val sent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { sent += it }, wakelock = NoOpSyncWakelock)
        try {
            val harness = Harness(mapOf(DEVICE_ID to device), engine, sent)
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()
            advanceUntilIdle()
            harness.handler.onText("""{"type":"sync_request","mode":"full"}""")
            advanceUntilIdle()
            val types = sent.map {
                Json.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.content
            }
            assertThat(types).contains("sync_started")
            assertThat(types).contains("sync_complete")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
        }
    }

    // -- Round 36 phase 2: note frames --------------------------------

    @Test fun `create_note before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"create_note","client_note_id":"uuid-9","title":"Ideas"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `note frames after auth dispatch to the note engine`() = runTest {
        val source = FakeSyncMessageSource()
        val noteSource = mockk<NoteSyncSource>(relaxed = true)
        coEvery { noteSource.createNote(any(), any()) } returns CreateNoteResult.Created(
            SyncedNote(
                id = "7",
                title = "Ideas",
                createdAt = 1000L,
                updatedAt = 1000L,
                lastMessageAt = null,
                lastMessagePreview = null,
                pinned = false,
                archived = false,
                messageCount = 0,
            ),
        )
        val sent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            noteSource = noteSource,
        )
        try {
            assertThat(engine.noteEngine).isNotNull()
            val harness = Harness(mapOf(DEVICE_ID to device), engine, sent)
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()
            advanceUntilIdle()
            harness.handler.onText(
                """{"type":"create_note","client_note_id":"uuid-9","title":"Ideas"}""",
            )
            advanceUntilIdle()
            val types = sent.map {
                Json.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.content
            }
            assertThat(types).contains("note_created")
            assertThat(harness.closes).isEmpty()
            coVerify { noteSource.createNote("uuid-9", "Ideas") }
        } finally {
            engine.stop()
        }
    }

    @Test fun `note frames after auth without a note engine are ignored`() = runTest {
        // A SyncEngine built without a note source (the production
        // hub always has one; tests may not) never crashes on a
        // note frame — the dispatch is a no-op.
        val source = FakeSyncMessageSource()
        val sent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { sent += it }, wakelock = NoOpSyncWakelock)
        try {
            assertThat(engine.noteEngine).isNull()
            val harness = Harness(mapOf(DEVICE_ID to device), engine, sent)
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            advanceUntilIdle()
            val sentAfterAuth = sent.size
            harness.handler.onText(
                """{"type":"create_note","client_note_id":"uuid-9","title":"Ideas"}""",
            )
            advanceUntilIdle()
            assertThat(sent).hasSize(sentAfterAuth)
            assertThat(harness.closes).isEmpty()
            assertThat(harness.handler.isAuthenticated).isTrue()
        } finally {
            engine.stop()
        }
    }

    @Test fun `malformed frame before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("not json at all")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `malformed frame after auth sends error and closes`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.onText("{broken")
        val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
        assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `unknown type before auth fails with protocol`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"future_thing"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `unknown type after auth sends error and stays open`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.onText("""{"type":"future_thing"}""")
        val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
        assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        assertThat(harness.closes).isEmpty()
        assertThat(harness.handler.isAuthenticated).isTrue()
    }

    @Test fun `auth timeout closes an unauthenticated socket only`() = runTest {
        val unauthed = Harness(mapOf(DEVICE_ID to device))
        unauthed.handler.onAuthTimeout()
        assertThat(unauthed.closes).hasSize(1)

        val authed = authenticatedHarness()
        authed.handler.onAuthTimeout()
        assertThat(authed.closes).isEmpty()
    }

    @Test fun `revoke sends revoked first, then closes`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.revoke()
        assertThat(harness.sent.last()).isEqualTo("""{"type":"revoked"}""")
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `lastReceivedAtMs moves on every frame`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        val before = harness.handler.lastReceivedAtMs
        harness.handler.onText(helloJson())
        assertThat(harness.handler.lastReceivedAtMs).isAtLeast(before)
    }

    // -- Slice 3: send + write-back frames need auth ------------------

    @Test fun `an unauthenticated send_message fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"send_message","client_message_id":"$CLIENT_KEY","conversation_id":"123","body":"Hi"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
        assertThat(harness.handler.isAuthenticated).isFalse()
    }

    @Test fun `an unauthenticated action frame fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"set_pin","conversation_id":"123","value":true}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated send_message reaches the engine and answers message_sent`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"send_message","client_message_id":"$CLIENT_KEY",""" +
                    """"conversation_id":"123","body":"See you at 6"}""",
            )
            advanceUntilIdle()
            assertThat(source.sends).containsExactly(
                SendCall(CLIENT_KEY, 123L, "See you at 6", null),
            )
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("message_sent")
            assertThat(ack["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an authenticated action frame reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText("""{"type":"mark_read","conversation_id":"123"}""")
            harness.handler.onText("""{"type":"mark_all_read"}""")
            harness.handler.onText("""{"type":"set_muted","conversation_id":"456","value":true}""")
            harness.handler.onText("""{"type":"set_blocked","conversation_id":"789","value":true}""")
            harness.handler.onText("""{"type":"set_vault","conversation_id":"123","value":true}""")
            advanceUntilIdle()
            assertThat(source.actions).containsExactly(
                ActionCall("mark_read", 123L),
                ActionCall("mark_all_read"),
                ActionCall("set_muted", 456L, value = true),
                ActionCall("set_blocked", 789L, value = true),
                ActionCall("set_vault", 123L, value = true),
            ).inOrder()
            assertThat(engineSent).hasSize(5)
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Category mutes -------------------------------------------------

    @Test fun `an authenticated set_category_muted reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText("""{"type":"set_category_muted","category":"otp","muted":true}""")
            advanceUntilIdle()
            assertThat(source.categoryMuteSets).containsExactly(CategoryMuteCall("otp", true))
            val results = engineSent.filter { it.frameType() == "action_result" }
            assertThat(results).hasSize(1)
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_category_muted")
            assertThat(result["category"]?.jsonPrimitive?.content).isEqualTo("otp")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_category_muted fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"set_category_muted","category":"otp","muted":true}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated set_conversation_categories reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"set_conversation_categories","conversation_id":"123","""" +
                    """categories":["builtin:otp","custom:12"]}""",
            )
            advanceUntilIdle()
            assertThat(source.conversationCategorySets).containsExactly(
                ConversationCategorySetCall(123L, listOf("builtin:otp", "custom:12")),
            )
            val results = engineSent.filter { it.frameType() == "action_result" }
            assertThat(results).hasSize(1)
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_conversation_categories")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_conversation_categories fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"set_conversation_categories","conversation_id":"123","categories":[]}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Round 57: maps provider sync ---------------------------------

    @Test fun `an authenticated set_maps_provider reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"set_maps_provider","provider":"google","updated_at":1795000000000}""",
            )
            advanceUntilIdle()
            assertThat(source.mapsProviderSets).containsExactly(
                MapsProviderSetCall(provider = "google", updatedAt = 1_795_000_000_000L),
            )
            val results = engineSent.filter { it.frameType() == "action_result" }
            assertThat(results).hasSize(1)
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_maps_provider")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_maps_provider fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"set_maps_provider","provider":"google","updated_at":1795000000000}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Round 42: E2E frames -------------------------------------------

    @Test fun `an authenticated set_e2e_verified reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText("""{"type":"set_e2e_verified","address":"+33612345678","verified":true}""")
            advanceUntilIdle()
            val results = engineSent.filter { it.frameType() == "action_result" }
            assertThat(results).hasSize(1)
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_e2e_verified")
            assertThat(result["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
            // No E2E source on this test engine: the refusal itself
            // proves the frame reached the engine's handler.
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_e2e_verified fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"set_e2e_verified","address":"+33612345678","verified":true}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated retry_e2e_probe reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText("""{"type":"retry_e2e_probe","address":"+33612345678"}""")
            advanceUntilIdle()
            val results = engineSent.filter { it.frameType() == "action_result" }
            assertThat(results).hasSize(1)
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("retry_e2e_probe")
            assertThat(result["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
            // No E2E source on this test engine: the refusal itself
            // proves the frame reached the engine's handler.
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated retry_e2e_probe fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"retry_e2e_probe","address":"+33612345678"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Round 69: send_read_receipt --------------------------------------

    @Test fun `an authenticated send_read_receipt reaches the engine and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"send_read_receipt","conversation_id":"11","read_up_to":1800000000000}""",
            )
            advanceUntilIdle()
            coVerify { e2e.sendReadReceipt(11L, 1_800_000_000_000L) }
            // Fire-and-forget: the engine answers nothing, either way.
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated send_read_receipt fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"send_read_receipt","conversation_id":"11","read_up_to":1800000000000}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `a malformed send_read_receipt is a protocol violation and closes`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            // Missing `read_up_to`: the frame cannot be decoded.
            harness.handler.onText("""{"type":"send_read_receipt","conversation_id":"11"}""")
            assertThat(harness.closes).hasSize(1)
            val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Round 73: send_group_read_receipt ------------------------------

    @Test fun `an authenticated send_group_read_receipt reaches the engine and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"send_group_read_receipt","conversation_id":"11","read_up_to":1800000000000}""",
            )
            advanceUntilIdle()
            coVerify { e2e.sendGroupReadReceipt(11L, 1_800_000_000_000L) }
            // Fire-and-forget: the engine answers nothing, either way.
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated send_group_read_receipt fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"send_group_read_receipt","conversation_id":"11","read_up_to":1800000000000}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Round 73: set_encryption_setting -------------------------------

    @Test fun `an authenticated set_encryption_setting reaches the engine and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        coEvery { e2e.setEncryptionSetting(any(), any()) } returns ActionResult(ok = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"set_encryption_setting","setting":"read_receipts","value":false}""",
            )
            advanceUntilIdle()
            coVerify { e2e.setEncryptionSetting("read_receipts", false) }
            assertThat(engineSent).hasSize(1)
            val result = Json.parseToJsonElement(engineSent.single()).jsonObject
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_encryption_setting")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_encryption_setting fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"set_encryption_setting","setting":"read_receipts","value":false}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Display-settings sync: set_display_setting ---------------------

    @Test fun `an authenticated set_display_setting reaches the engine and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        coEvery { e2e.setDisplaySetting(any(), any()) } returns ActionResult(ok = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"set_display_setting","setting":"preview_lines","value":1}""",
            )
            advanceUntilIdle()
            coVerify { e2e.setDisplaySetting("preview_lines", JsonPrimitive(1)) }
            assertThat(engineSent).hasSize(1)
            val result = Json.parseToJsonElement(engineSent.single()).jsonObject
            assertThat(result["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("set_display_setting")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated set_display_setting fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"set_display_setting","setting":"show_avatars","value":false}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    // -- Round 70: send_typing ------------------------------------------

    @Test fun `an authenticated send_typing reaches the engine and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"send_typing","conversation_id":"11","typing":true}""",
            )
            advanceUntilIdle()
            coVerify { e2e.sendTyping(11L, true) }
            // Fire-and-forget: the engine answers nothing, either way.
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated send_typing fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"send_typing","conversation_id":"11","typing":true}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `a malformed send_typing is a protocol violation and closes`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            // Missing `typing`: the frame cannot be decoded.
            harness.handler.onText("""{"type":"send_typing","conversation_id":"11"}""")
            assertThat(harness.closes).hasSize(1)
            val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Round 72: send_presence --------------------------------------

    @Test fun `an authenticated send_presence reaches the engine and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"send_presence","conversation_id":"11","viewing":true,"t":1800000000000}""",
            )
            advanceUntilIdle()
            coVerify { e2e.sendPresence(11L, PresenceSignal.of(true)) }
            // Fire-and-forget: the engine answers nothing, either way.
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated send_presence fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"send_presence","conversation_id":"11","viewing":true}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `a malformed send_presence is a protocol violation and closes`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            // Missing `viewing`: the frame cannot be decoded.
            harness.handler.onText("""{"type":"send_presence","conversation_id":"11"}""")
            assertThat(harness.closes).hasSize(1)
            val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Round 71: rename_conversation ------------------------------------

    @Test fun `an authenticated rename_conversation reaches the engine and answers nothing`() = runTest {
        val source = FakeSyncMessageSource()
        val e2e = mockk<E2eSyncSource>(relaxed = true)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            e2eSource = e2e,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            harness.handler.onText(
                """{"type":"rename_conversation","conversation_id":"11","custom_name":"Family"}""",
            )
            advanceUntilIdle()
            coVerify { e2e.renameGroup(11L, "Family") }
            // Fire-and-forget: the engine answers nothing, either way.
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an unauthenticated rename_conversation fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"rename_conversation","conversation_id":"11","custom_name":"Family"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `a malformed rename_conversation is a protocol violation and closes`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))

            // Missing `conversation_id`: the frame cannot be decoded.
            harness.handler.onText("""{"type":"rename_conversation","custom_name":"Family"}""")
            assertThat(harness.closes).hasSize(1)
            val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Slice 5: contact frames ----------------------------------------

    @Test fun `an unauthenticated contacts_request fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"contacts_request"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an unauthenticated avatar_request fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText("""{"type":"avatar_request","address":"+15551234567"}""")
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated contacts_request reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        source.contactsSnapshot = listOf(sampleContact(id = 1L))
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText("""{"type":"contacts_request"}""")
            advanceUntilIdle()
            assertThat(source.contactsCalls).isEqualTo(1)
            assertThat(engineSent).hasSize(1)
            val batch = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(batch["type"]?.jsonPrimitive?.content).isEqualTo("contacts")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `an authenticated avatar_request reaches the engine`() = runTest {
        val source = FakeSyncMessageSource()
        source.openAvatarResult = AvatarOpenResult.Unknown
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText("""{"type":"avatar_request","address":"+15551234567"}""")
            advanceUntilIdle()
            assertThat(source.avatarRequests).containsExactly("+15551234567")
            assertThat(engineSent).hasSize(1)
            val error = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("attachment_error")
            assertThat(error["attachment_id"]?.jsonPrimitive?.content)
                .isEqualTo("avatar:+15551234567")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Sticker Round B: pack file requests ---------------------------

    @Test fun `an unauthenticated sticker_pack_file_request fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"sticker_pack_file_request","pack_id":"pack-1","file":"0.webp"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated sticker_pack_file_request with no pack source answers unknown`() = runTest {
        // The engine exists but was built without a pack source:
        // the request is answered with a sticker_pack_file_error,
        // never silence (the desktop would wait forever).
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"sticker_pack_file_request","pack_id":"pack-1","file":"0.webp"}""",
            )
            advanceUntilIdle()
            val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
            assertThat(error["type"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_pack_file_error")
            assertThat(error["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
            assertThat(error["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
            assertThat(error["code"]?.jsonPrimitive?.content)
                .isEqualTo("unknown_sticker_file")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Tablet pack upload: upload + write-backs ----------------------

    private fun stickerPackUploadJson(): String =
        """{"type":"sticker_pack_upload","pack":{"id":"pack-1","title":"Cats",""" +
            """"cover_file":"0.webp","created_at":5,"stickers":[""" +
            """{"file":"0.webp","emoji":"x","size_bytes":10,""" +
            """"sha256":"${"a".repeat(64)}"}]}}"""

    @Test fun `unauthenticated pack upload and write-backs fail with protocol and close`() =
        runTest {
            val frames = listOf(
                stickerPackUploadJson(),
                """{"type":"rename_sticker_pack","pack_id":"pack-1","title":"Dogs"}""",
                """{"type":"remove_sticker_pack","pack_id":"pack-1"}""",
                """{"type":"reorder_sticker_packs","order":["pack-1"]}""",
            )
            for (frame in frames) {
                val harness = Harness(mapOf(DEVICE_ID to device))
                harness.handler.onText(frame)
                assertThat(harness.lastAuthFailedReason())
                    .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
                assertThat(harness.closes).hasSize(1)
                assertThat(harness.handler.isAuthenticated).isFalse()
            }
        }

    @Test fun `authenticated pack upload and write-backs dispatch to the pack engine`() =
        runTest {
            val packSource = mockk<StickerPackSyncSource>(relaxed = true)
            every { packSource.observeStickerPacks() } returns flowOf(
                SyncProtocol.StickerPacks(packs = emptyList()),
            )
            coEvery { packSource.planStickerPackUpload(any(), any()) } returns
                StickerPackSyncSource.UploadPlan.AlreadyPresent
            coEvery { packSource.renameStickerPack("pack-1", "Dogs") } returns true
            coEvery { packSource.removeStickerPack("pack-2") } returns true
            coEvery {
                packSource.reorderStickerPacks(listOf("pack-2", "pack-1"))
            } returns true
            val engineSent = mutableListOf<String>()
            val engine = SyncEngine(
                FakeSyncMessageSource(),
                this,
                send = { engineSent += it },
                wakelock = NoOpSyncWakelock,
                stickerPackSource = packSource,
            )
            val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
            try {
                harness.handler.onText(helloJson())
                harness.handler.onText(authJson(harness.challengeBytes()))
                assertThat(harness.handler.isAuthenticated).isTrue()
                advanceUntilIdle()
                engineSent.clear()

                harness.handler.onText(stickerPackUploadJson())
                harness.handler.onText(
                    """{"type":"rename_sticker_pack","pack_id":"pack-1","title":"Dogs"}""",
                )
                harness.handler.onText(
                    """{"type":"remove_sticker_pack","pack_id":"pack-2"}""",
                )
                harness.handler.onText(
                    """{"type":"reorder_sticker_packs","order":["pack-2","pack-1"]}""",
                )
                advanceUntilIdle()

                val frames = engineSent.map {
                    Json.parseToJsonElement(it).jsonObject
                }
                assertThat(frames.map { it["type"]?.jsonPrimitive?.content })
                    .containsExactly(
                        "sticker_pack_upload_result",
                        "action_result",
                        "action_result",
                        "action_result",
                    ).inOrder()
                assertThat(frames[0]["pack_id"]?.jsonPrimitive?.content)
                    .isEqualTo("pack-1")
                assertThat(frames[0]["code"]?.jsonPrimitive?.content)
                    .isEqualTo("already_present")
                assertThat(
                    frames.drop(1).map { it["action"]?.jsonPrimitive?.content },
                ).containsExactly(
                    "rename_sticker_pack",
                    "remove_sticker_pack",
                    "reorder_sticker_packs",
                ).inOrder()
                assertThat(frames[1]["pack_id"]?.jsonPrimitive?.content)
                    .isEqualTo("pack-1")
                assertThat(frames[2]["pack_id"]?.jsonPrimitive?.content)
                    .isEqualTo("pack-2")
                assertThat(harness.closes).isEmpty()
                coVerify(exactly = 1) { packSource.planStickerPackUpload(any(), any()) }
                coVerify(exactly = 1) {
                    packSource.renameStickerPack("pack-1", "Dogs")
                }
                coVerify(exactly = 1) { packSource.removeStickerPack("pack-2") }
                coVerify(exactly = 1) {
                    packSource.reorderStickerPacks(listOf("pack-2", "pack-1"))
                }
            } finally {
                engine.stop()
                advanceUntilIdle()
            }
        }

    @Test fun `pack upload and write-backs with no pack source answer refusals`() = runTest {
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            FakeSyncMessageSource(),
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()
            advanceUntilIdle()
            harness.sent.clear()
            engineSent.clear()

            harness.handler.onText(stickerPackUploadJson())
            harness.handler.onText(
                """{"type":"rename_sticker_pack","pack_id":"pack-1","title":"Dogs"}""",
            )
            harness.handler.onText(
                """{"type":"remove_sticker_pack","pack_id":"pack-1"}""",
            )
            harness.handler.onText(
                """{"type":"reorder_sticker_packs","order":["pack-1"]}""",
            )
            advanceUntilIdle()

            val frames = harness.sent.map {
                Json.parseToJsonElement(it).jsonObject
            }
            assertThat(frames.map { it["type"]?.jsonPrimitive?.content })
                .containsExactly(
                    "sticker_pack_upload_result",
                    "action_result",
                    "action_result",
                    "action_result",
                ).inOrder()
            assertThat(frames.all { it["ok"]?.jsonPrimitive?.content == "false" })
                .isTrue()
            assertThat(frames.all { it["code"]?.jsonPrimitive?.content == "internal" })
                .isTrue()
            assertThat(engineSent).isEmpty()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Create conversation --------------------------------------------

    @Test fun `an unauthenticated create_conversation fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"create_conversation","addresses":["+15551234567"],"custom_name":"Family"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated create_conversation reaches the engine and answers conversation_created`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"create_conversation","addresses":["+15551234567","+15550001111"],"custom_name":"Family"}""",
            )
            advanceUntilIdle()
            assertThat(source.creates).containsExactly(
                CreateCall(listOf("+15551234567", "+15550001111"), "Family"),
            )
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("conversation_created")
            assertThat(ack["conversation"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                .isEqualTo("123")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    @Test fun `a send frame with no engine answers error and stays open`() = runTest {
        val harness = authenticatedHarness()
        harness.handler.onText(
            """{"type":"send_message","client_message_id":"$CLIENT_KEY","conversation_id":"123","body":"Hi"}""",
        )
        val error = Json.parseToJsonElement(harness.sent.last()).jsonObject
        assertThat(error["type"]?.jsonPrimitive?.content).isEqualTo("error")
        assertThat(harness.closes).isEmpty()
        assertThat(harness.handler.isAuthenticated).isTrue()
    }

    // -- Round 71: cancel by row id --------------------------------------

    @Test fun `an unauthenticated cancel_scheduled_by_id fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"cancel_scheduled_by_id","message_id":"4242"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated cancel_scheduled_by_id reaches the engine and answers schedule_cancelled`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"cancel_scheduled_by_id","message_id":"4242"}""",
            )
            advanceUntilIdle()
            assertThat(source.cancelByIds).containsExactly(4242L)
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("schedule_cancelled")
            assertThat(ack["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Round 3: contact photo -----------------------------------------

    @Test fun `an unauthenticated set_contact_photo fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"set_contact_photo","address":"+15551234567","photo_base64url":"_9j_"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated set_contact_photo reaches the engine and answers action_result`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"set_contact_photo","address":"+15551234567","photo_base64url":"_9j_"}""",
            )
            advanceUntilIdle()
            assertThat(source.photoSets.map { it.address }).containsExactly("+15551234567")
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(ack["action"]?.jsonPrimitive?.content).isEqualTo("set_contact_photo")
            assertThat(ack["address"]?.jsonPrimitive?.content).isEqualTo("+15551234567")
            assertThat(ack["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Live calls: dial -----------------------------------------------

    @Test fun `an unauthenticated dial_request fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"dial_request","number":"+15551234567"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated dial_request reaches the engine and answers dial_result`() = runTest {
        val dialer = FakeCallDialer(outcome = DialOutcome.Success)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            FakeSyncMessageSource(),
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            callDialer = dialer,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"dial_request","number":"+15551234567"}""",
            )
            advanceUntilIdle()
            assertThat(dialer.dialedNumbers).containsExactly("+15551234567")
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("dial_result")
            assertThat(ack["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Live calls: end call -------------------------------------------

    @Test fun `an unauthenticated end_call_request fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"end_call_request"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)
    }

    @Test fun `an authenticated end_call_request reaches the engine and answers end_call_result`() = runTest {
        val dialer = FakeCallDialer(endOutcome = EndCallOutcome.Success)
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(
            FakeSyncMessageSource(),
            this,
            send = { engineSent += it },
            wakelock = NoOpSyncWakelock,
            callDialer = dialer,
        )
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"end_call_request"}""",
            )
            advanceUntilIdle()
            assertThat(dialer.endCallCount).isEqualTo(1)
            assertThat(engineSent).hasSize(1)
            val ack = Json.parseToJsonElement(engineSent.first()).jsonObject
            assertThat(ack["type"]?.jsonPrimitive?.content).isEqualTo("end_call_result")
            assertThat(ack["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Slice 4: attachment-byte frames need auth ----------------------

    @Test fun `an unauthenticated attachment frame fails with protocol and closes`() = runTest {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(
            """{"type":"attachment_request","attachment_id":"12","message_id":"789"}""",
        )
        assertThat(harness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(harness.closes).hasSize(1)

        val uploadHarness = Harness(mapOf(DEVICE_ID to device))
        uploadHarness.handler.onText(
            """{"type":"attachment_upload_start","client_message_id":"$CLIENT_KEY","index":0,""" +
                """"mime_type":"image/jpeg","size_bytes":1024,"sha256":"ab12"}""",
        )
        assertThat(uploadHarness.lastAuthFailedReason())
            .isEqualTo(SyncProtocol.AuthFailed.PROTOCOL)
        assertThat(uploadHarness.closes).hasSize(1)
    }

    @Test fun `authenticated attachment frames reach the engine`() = runTest {
        val source = FakeSyncMessageSource()
        val engineSent = mutableListOf<String>()
        val engine = SyncEngine(source, this, send = { engineSent += it }, wakelock = NoOpSyncWakelock)
        val harness = Harness(mapOf(DEVICE_ID to device), engine = engine)
        try {
            harness.handler.onText(helloJson())
            harness.handler.onText(authJson(harness.challengeBytes()))
            assertThat(harness.handler.isAuthenticated).isTrue()

            harness.handler.onText(
                """{"type":"attachment_upload_start","client_message_id":"$CLIENT_KEY","index":0,""" +
                    """"mime_type":"image/jpeg","file_name":"photo.jpg","size_bytes":1024,"sha256":"ab12"}""",
            )
            harness.handler.onText(
                """{"type":"attachment_request","attachment_id":"12","message_id":"789"}""",
            )
            advanceUntilIdle()
            assertThat(source.uploadStarts).containsExactly(
                UploadStartCall(CLIENT_KEY, 0, "image/jpeg", "photo.jpg", 1024, "ab12"),
            )
            assertThat(source.attachmentRequests).containsExactly(12L to 789L)
            val types = engineSent.map {
                Json.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.content
            }
            // The fake answers `ready` for the upload and `unknown`
            // for the download (no attachment is staged).
            assertThat(types).containsExactly("attachment_upload_ready", "attachment_error").inOrder()
            assertThat(harness.closes).isEmpty()
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    private fun helloJson(): String = SyncProtocol.encodeHello(
        SyncProtocol.Hello(
            protocol = SyncProtocol.PROTOCOL_VERSION,
            deviceId = DEVICE_ID,
            kind = "desktop",
            name = "Kristin's MacBook",
        ),
    )

    /** Signs [challenge] with [key] (default: the linked device's key) and builds the auth frame. */
    private fun authJson(
        challenge: ByteArray,
        deviceId: String = DEVICE_ID,
        key: Ed25519PrivateKeyParameters = privateKey,
    ): String {
        val signer = Ed25519Signer()
        signer.init(true, key)
        signer.update(challenge, 0, challenge.size)
        val signature = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.generateSignature())
        return """{"type":"auth","device_id":"$deviceId","signature":"$signature"}"""
    }

    /** Decodes the challenge the handler just sent (the last frame). */
    private fun Harness.challengeBytes(): ByteArray {
        val obj = Json.parseToJsonElement(sent.last()).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("challenge")
        val b64 = obj["challenge"]!!.jsonPrimitive.content
        return Base64.getUrlDecoder().decode(QrPairing.padBase64(b64))
    }

    /** A harness that has completed the hello → challenge → auth flow. */
    private suspend fun authenticatedHarness(): Harness {
        val harness = Harness(mapOf(DEVICE_ID to device))
        harness.handler.onText(helloJson())
        harness.handler.onText(authJson(harness.challengeBytes()))
        assertThat(harness.handler.isAuthenticated).isTrue()
        return harness
    }

    companion object {
        private const val DEVICE_ID = "123e4567-e89b-12d3-a456-426614174000"
        private const val HUB_ID = "123e4567-e89b-12d3-a456-426614174099"
        private const val HUB_NAME = "Pixel 8"
        private const val CLIENT_KEY = "3f2a1b00-0000-4000-8000-00000000c41d"
    }
}
