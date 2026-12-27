/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedPresenceEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Client mode — the server→client frame parser: every frame the hub
 * sends must land in the right [ServerFrame], and anything broken
 * must come back [ServerFrame.Malformed] (never throw — the channel
 * stays up). The auth encoder ([ClientFrames.encodeAuth]) must carry
 * the `type` the hub's parser needs plus the auth fields.
 */
class ServerFrameParserTest {

    @Test fun `challenge parses`() {
        val frame = ServerFrameParser.parse("""{"type":"challenge","challenge":"AAECAwQ"}""")
        assertThat(frame).isInstanceOf(ServerFrame.Challenge::class.java)
        assertThat((frame as ServerFrame.Challenge).value.challenge).isEqualTo("AAECAwQ")
    }

    @Test fun `auth_ok parses with hub identity`() {
        val frame = ServerFrameParser.parse(
            """{"type":"auth_ok","hub_id":"hub-1","hub_name":"Kristin's Pixel"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.AuthOk::class.java)
        val value = (frame as ServerFrame.AuthOk).value
        assertThat(value.hubId).isEqualTo("hub-1")
        assertThat(value.hubName).isEqualTo("Kristin's Pixel")
    }

    @Test fun `auth_failed parses with reason`() {
        val frame = ServerFrameParser.parse("""{"type":"auth_failed","reason":"unknown_device"}""")
        assertThat(frame).isInstanceOf(ServerFrame.AuthFailed::class.java)
        val value = (frame as ServerFrame.AuthFailed).value
        assertThat(value.reason).isEqualTo(SyncProtocol.AuthFailed.UNKNOWN_DEVICE)
    }

    @Test fun `ping and pong parse with the timestamp`() {
        val ping = ServerFrameParser.parse("""{"type":"ping","t":12345}""")
        assertThat(ping).isInstanceOf(ServerFrame.Ping::class.java)
        assertThat((ping as ServerFrame.Ping).value.t).isEqualTo(12345L)
        val pong = ServerFrameParser.parse("""{"type":"pong","t":12345}""")
        assertThat(pong).isInstanceOf(ServerFrame.Pong::class.java)
        assertThat((pong as ServerFrame.Pong).value.t).isEqualTo(12345L)
    }

    @Test fun `revoked parses without a payload`() {
        val frame = ServerFrameParser.parse("""{"type":"revoked"}""")
        assertThat(frame).isEqualTo(ServerFrame.Revoked)
    }

    @Test fun `error parses with the message`() {
        val frame = ServerFrameParser.parse("""{"type":"error","message":"boom"}""")
        assertThat(frame).isInstanceOf(ServerFrame.Error::class.java)
        assertThat((frame as ServerFrame.Error).value.message).isEqualTo("boom")
    }

    @Test fun `sync_started parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sync_started","mode":"full","total_conversations":3,""" +
                """"total_messages":42,"cursor_message_id":"","hub_is_default_sms":true}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.SyncStarted::class.java)
        val value = (frame as ServerFrame.SyncStarted).value
        assertThat(value.mode).isEqualTo("full")
        assertThat(value.totalConversations).isEqualTo(3)
        assertThat(value.totalMessages).isEqualTo(42L)
        assertThat(value.hubIsDefaultSms).isTrue()
    }

    @Test fun `sync_complete and hub_status parse`() {
        val complete = ServerFrameParser.parse("""{"type":"sync_complete","cursor_message_id":"m-9"}""")
        assertThat(complete).isInstanceOf(ServerFrame.SyncComplete::class.java)
        assertThat((complete as ServerFrame.SyncComplete).value.cursorMessageId).isEqualTo("m-9")
        val status = ServerFrameParser.parse("""{"type":"hub_status","is_default_sms":false}""")
        assertThat(status).isInstanceOf(ServerFrame.HubStatus::class.java)
        assertThat((status as ServerFrame.HubStatus).value.isDefaultSms).isFalse()
    }

    @Test fun `typing parses with all fields`() {
        val frame = ServerFrameParser.parse(
            """{"type":"typing","conversation_id":"123","sender":"+14845551234",""" +
                """"typing":true,"t":1732800000000}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.Typing::class.java)
        val value = (frame as ServerFrame.Typing).value
        assertThat(value.conversationId).isEqualTo("123")
        assertThat(value.sender).isEqualTo("+14845551234")
        assertThat(value.typing).isTrue()
        assertThat(value.t).isEqualTo(1_732_800_000_000L)
    }

    @Test fun `wrongly shaped typing frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"typing","conversation_id":"123"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `presence parses with all fields`() {
        val frame = ServerFrameParser.parse(
            """{"type":"presence","conversation_id":"123","sender":"+33612345678",""" +
                """"viewing":true,"t":1732800000000}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.Presence::class.java)
        val value = (frame as ServerFrame.Presence).value
        assertThat(value.conversationId).isEqualTo("123")
        assertThat(value.sender).isEqualTo("+33612345678")
        assertThat(value.viewing).isTrue()
        assertThat(value.t).isEqualTo(1_732_800_000_000L)
    }

    @Test fun `wrongly shaped presence frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"presence","conversation_id":"123"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `presence_snapshot parses with entries`() {
        val frame = ServerFrameParser.parse(
            """{"type":"presence_snapshot","entries":""" +
                """[{"conversation_id":"123","last_seen":1732800000000},""" +
                """{"conversation_id":"124","last_seen":1732800001000}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.PresenceSnapshot::class.java)
        val value = (frame as ServerFrame.PresenceSnapshot).value
        assertThat(value.entries).hasSize(2)
        assertThat(value.entries[0].conversationId).isEqualTo("123")
        assertThat(value.entries[0].lastSeen).isEqualTo(1_732_800_000_000L)
        assertThat(value.entries[1].conversationId).isEqualTo("124")
        assertThat(value.entries[1].lastSeen).isEqualTo(1_732_800_001_000L)
    }

    @Test fun `an empty presence_snapshot parses as an empty snapshot`() {
        val frame = ServerFrameParser.parse("""{"type":"presence_snapshot","entries":[]}""")
        assertThat(frame).isInstanceOf(ServerFrame.PresenceSnapshot::class.java)
        assertThat((frame as ServerFrame.PresenceSnapshot).value.entries).isEmpty()
    }

    @Test fun `presence_snapshot parses the last_seen object-map fallback`() {
        val frame = ServerFrameParser.parse(
            """{"type":"presence_snapshot","last_seen":""" +
                """{"123":1732800000000,"124":1732800001000}}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.PresenceSnapshot::class.java)
        val value = (frame as ServerFrame.PresenceSnapshot).value
        assertThat(value.entries).hasSize(2)
        assertThat(value.entries).contains(
            SyncedPresenceEntry("123", 1_732_800_000_000L),
        )
        assertThat(value.entries).contains(
            SyncedPresenceEntry("124", 1_732_800_001_000L),
        )
    }

    @Test fun `wrongly shaped presence_snapshot frame is Malformed`() {
        // Neither the entries array nor the last_seen map: not a
        // snapshot at all, so the frame must not wipe the map.
        val frame = ServerFrameParser.parse("""{"type":"presence_snapshot"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
        val badEntry = ServerFrameParser.parse(
            """{"type":"presence_snapshot","entries":[{"conversation_id":"123"}]}""",
        )
        assertThat(badEntry).isEqualTo(ServerFrame.Malformed)
    }

    // -- Round 72: scheduled frames ---------------------------------

    @Test fun `scheduled_messages parses with entries`() {
        val frame = ServerFrameParser.parse(
            """{"type":"scheduled_messages","entries":""" +
                """[{"message_id":"4242","conversation_id":"123","body":"Happy birthday!",""" +
                """"send_at":1800000000000,"state":"pending","has_attachments":false},""" +
                """{"message_id":"4243","conversation_id":"124","body":"","send_at":1800000001000,""" +
                """"state":"pending","has_attachments":true}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ScheduledMessages::class.java)
        val value = (frame as ServerFrame.ScheduledMessages).value
        assertThat(value.entries).hasSize(2)
        assertThat(value.entries[0].messageId).isEqualTo("4242")
        assertThat(value.entries[0].conversationId).isEqualTo("123")
        assertThat(value.entries[0].body).isEqualTo("Happy birthday!")
        assertThat(value.entries[0].sendAt).isEqualTo(1_800_000_000_000L)
        assertThat(value.entries[0].state).isEqualTo("pending")
        assertThat(value.entries[0].hasAttachments).isFalse()
        assertThat(value.entries[1].messageId).isEqualTo("4243")
        assertThat(value.entries[1].body).isEmpty()
        assertThat(value.entries[1].hasAttachments).isTrue()
    }

    @Test fun `an empty scheduled_messages parses as an empty snapshot`() {
        val frame = ServerFrameParser.parse("""{"type":"scheduled_messages","entries":[]}""")
        assertThat(frame).isInstanceOf(ServerFrame.ScheduledMessages::class.java)
        assertThat((frame as ServerFrame.ScheduledMessages).value.entries).isEmpty()
    }

    @Test fun `wrongly shaped scheduled_messages frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"scheduled_messages"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
        val badEntry = ServerFrameParser.parse(
            """{"type":"scheduled_messages","entries":[{"message_id":"4242"}]}""",
        )
        assertThat(badEntry).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `scheduled_message_new parses with all fields`() {
        val frame = ServerFrameParser.parse(
            """{"type":"scheduled_message_new","message_id":"4242","conversation_id":"123",""" +
                """"body":"Happy birthday!","send_at":1800000000000,"state":"pending"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ScheduledMessageNew::class.java)
        val value = (frame as ServerFrame.ScheduledMessageNew).value
        assertThat(value.messageId).isEqualTo("4242")
        assertThat(value.conversationId).isEqualTo("123")
        assertThat(value.body).isEqualTo("Happy birthday!")
        assertThat(value.sendAt).isEqualTo(1_800_000_000_000L)
        assertThat(value.state).isEqualTo("pending")
    }

    @Test fun `wrongly shaped scheduled_message_new frame is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"scheduled_message_new","message_id":"4242","conversation_id":"123"}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `scheduled_message_cancelled parses with the row id`() {
        val frame = ServerFrameParser.parse(
            """{"type":"scheduled_message_cancelled","message_id":"4242"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ScheduledMessageCancelled::class.java)
        assertThat((frame as ServerFrame.ScheduledMessageCancelled).value.messageId)
            .isEqualTo("4242")
    }

    @Test fun `wrongly shaped scheduled_message_cancelled frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"scheduled_message_cancelled"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `set_chat_background parses an image with brightness`() {
        val frame = ServerFrameParser.parse(
            """{"type":"set_chat_background","conversation_id":"123","kind":"image",""" +
                """"image_b64":"/9j/AA==","brightness":75}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.SetChatBackground::class.java)
        val value = (frame as ServerFrame.SetChatBackground).value
        assertThat(value.conversationId).isEqualTo("123")
        assertThat(value.kind).isEqualTo("image")
        assertThat(value.imageB64).isEqualTo("/9j/AA==")
        assertThat(value.brightness).isEqualTo(75)
    }

    @Test fun `set_chat_background parses a colour and a clear`() {
        val color = ServerFrameParser.parse(
            """{"type":"set_chat_background","conversation_id":"123","kind":"color","color":"#C2185B"}""",
        )
        assertThat(color).isInstanceOf(ServerFrame.SetChatBackground::class.java)
        assertThat((color as ServerFrame.SetChatBackground).value.color).isEqualTo("#C2185B")
        val clear = ServerFrameParser.parse(
            """{"type":"set_chat_background","conversation_id":"123","kind":"clear"}""",
        )
        assertThat(clear).isInstanceOf(ServerFrame.SetChatBackground::class.java)
        assertThat((clear as ServerFrame.SetChatBackground).value.kind).isEqualTo("clear")
    }

    @Test fun `wrongly shaped set_chat_background frame is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"set_chat_background","conversation_id":"123"}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `set_chat_background encodes with the kind and payload`() {
        val json = ClientFrames.encodeSetChatBackground(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = "/9j/AA==",
                brightness = 75,
            ),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("set_chat_background")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(obj["kind"]?.jsonPrimitive?.content).isEqualTo("image")
        assertThat(obj["image_b64"]?.jsonPrimitive?.content).isEqualTo("/9j/AA==")
        assertThat(obj["brightness"]?.jsonPrimitive?.content).isEqualTo("75")
    }

    @Test fun `sync_request declares vault conversation support`() {
        // Vault conversation sync — the tablet always declares:
        // Vault conversations mirror into its Vault behind the
        // synced PIN, like Vault notes.
        val json = ClientFrames.encodeSyncRequest("full", "12345", "678")
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("sync_request")
        assertThat(obj["supports_vault_conversations"]?.jsonPrimitive?.content)
            .isEqualTo("true")
        assertThat(obj["since_message_id"]?.jsonPrimitive?.content).isEqualTo("12345")
    }

    @Test fun `set_vault encodes both directions`() {
        val into = Json.parseToJsonElement(
            ClientFrames.encodeSetVault(SyncProtocol.SetVault("123", true)),
        ).jsonObject
        assertThat(into["type"]?.jsonPrimitive?.content).isEqualTo("set_vault")
        assertThat(into["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(into["value"]?.jsonPrimitive?.content).isEqualTo("true")

        val out = Json.parseToJsonElement(
            ClientFrames.encodeSetVault(SyncProtocol.SetVault("123", false)),
        ).jsonObject
        assertThat(out["value"]?.jsonPrimitive?.content).isEqualTo("false")
    }

    @Test fun `cancel_scheduled_by_id encodes with the row id`() {
        val json = ClientFrames.encodeCancelScheduledById(
            SyncProtocol.CancelScheduledById("4242"),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("cancel_scheduled_by_id")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
    }

    @Test fun `custom_categories parses with categories and assignments`() {
        val frame = ServerFrameParser.parse(
            """{"type":"custom_categories","categories":""" +
                """[{"id":"12","name":"Family","color":"#1E4FD8","sort_order":0}],""" +
                """"assignments":[{"conversation_id":"123","categories":["builtin:otp","custom:12"]}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.CustomCategories::class.java)
        val value = (frame as ServerFrame.CustomCategories).value
        assertThat(value.categories).hasSize(1)
        assertThat(value.categories[0].id).isEqualTo("12")
        assertThat(value.categories[0].name).isEqualTo("Family")
        assertThat(value.categories[0].color).isEqualTo("#1E4FD8")
        assertThat(value.categories[0].sortOrder).isEqualTo(0)
        assertThat(value.assignments).hasSize(1)
        assertThat(value.assignments[0].conversationId).isEqualTo("123")
        assertThat(value.assignments[0].categories)
            .containsExactly("builtin:otp", "custom:12").inOrder()
    }

    @Test fun `wrongly shaped custom_categories frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"custom_categories","categories":"nope"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    // -- Gap 3: E2E frames ----------------------------------------

    @Test fun `e2e_safety_numbers parses with peers`() {
        val frame = ServerFrameParser.parse(
            """{"type":"e2e_safety_numbers","peers":""" +
                """[{"address":"+33612345678","state":"encrypted",""" +
                """"safety_number":"12345 67890 12345 67890 12345 67890 12345 67890 12345 67890 12345 67890",""" +
                """"verified":true},{"address":"+33698765432","state":"probing","verified":false}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.E2eSafetyNumbers::class.java)
        val value = (frame as ServerFrame.E2eSafetyNumbers).value
        assertThat(value.peers).hasSize(2)
        assertThat(value.peers[0].address).isEqualTo("+33612345678")
        assertThat(value.peers[0].state).isEqualTo("encrypted")
        assertThat(value.peers[0].safetyNumber).startsWith("12345 67890")
        assertThat(value.peers[0].verified).isTrue()
        // A peer without keys yet carries no number.
        assertThat(value.peers[1].safetyNumber).isNull()
        assertThat(value.peers[1].verified).isFalse()
    }

    @Test fun `wrongly shaped e2e_safety_numbers frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"e2e_safety_numbers"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `e2e_notices parses with notices`() {
        val frame = ServerFrameParser.parse(
            """{"type":"e2e_notices","notices":""" +
                """[{"id":"42","conversation_id":"123","kind":"activated","date":1800000000000},""" +
                """{"id":"43","conversation_id":"123","kind":"group_key_changed","date":1800000001000,""" +
                """"subject":"+33612345678"}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.E2eNotices::class.java)
        val value = (frame as ServerFrame.E2eNotices).value
        assertThat(value.notices).hasSize(2)
        assertThat(value.notices[0].id).isEqualTo("42")
        assertThat(value.notices[0].conversationId).isEqualTo("123")
        assertThat(value.notices[0].kind).isEqualTo("activated")
        assertThat(value.notices[0].date).isEqualTo(1_800_000_000_000L)
        assertThat(value.notices[0].subject).isNull()
        assertThat(value.notices[1].kind).isEqualTo("group_key_changed")
        assertThat(value.notices[1].subject).isEqualTo("+33612345678")
    }

    @Test fun `wrongly shaped e2e_notices frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"e2e_notices","notices":"nope"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    // -- Display-settings sync: display_settings ------------------

    @Test fun `display_settings parses with the three values`() {
        val frame = ServerFrameParser.parse(
            """{"type":"display_settings","show_avatars":false,"show_categories":true,"preview_lines":1}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.DisplaySettings::class.java)
        val value = (frame as ServerFrame.DisplaySettings).value
        assertThat(value.showAvatars).isFalse()
        assertThat(value.showCategories).isTrue()
        assertThat(value.previewLines).isEqualTo(1)
    }

    @Test fun `wrongly shaped display_settings frame is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"display_settings","show_avatars":true,"show_categories":true}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `display_settings with preview_lines outside 1 or 2 is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"display_settings","show_avatars":true,"show_categories":true,"preview_lines":3}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    // -- Vault-PIN sync: vault_pin ------------------------------------

    @Test fun `vault_pin parses the enabled gate with its verifier`() {
        val frame = ServerFrameParser.parse(
            """{"type":"vault_pin","vault_pin_enabled":true,"vault_pin_verifier":{"algorithm":"PBKDF2-HMA""" +
                """C-SHA512","salt_base64":"AAECAwQFBgcICQoLDA0ODw==","hash_base64":"ICEiIyQlJicoKSorLC0uLzAx""" +
                """MjM0NTY3ODk6Ozw9Pj8=","iterations":210000}}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.VaultPin::class.java)
        val value = (frame as ServerFrame.VaultPin).value
        assertThat(value.enabled).isTrue()
        assertThat(value.verifier?.algorithm).isEqualTo("PBKDF2-HMAC-SHA512")
        assertThat(value.verifier?.iterations).isEqualTo(210_000)
    }

    @Test fun `vault_pin parses the disabled gate with a null verifier`() {
        val frame = ServerFrameParser.parse(
            """{"type":"vault_pin","vault_pin_enabled":false,"vault_pin_verifier":null}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.VaultPin::class.java)
        val value = (frame as ServerFrame.VaultPin).value
        assertThat(value.enabled).isFalse()
        assertThat(value.verifier).isNull()
    }

    @Test fun `vault_pin enabled without a verifier is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"vault_pin","vault_pin_enabled":true,"vault_pin_verifier":null}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `vault_pin with a weak iteration count is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"vault_pin","vault_pin_enabled":true,"vault_pin_verifier":{"algorithm":"PBKDF2-HMA""" +
                """C-SHA512","salt_base64":"AAECAwQFBgcICQoLDA0ODw==","hash_base64":"ICEiIyQlJicoKSorLC0uLzAx""" +
                """MjM0NTY3ODk6Ozw9Pj8=","iterations":1000}}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `vault_pin without the verifier key is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"vault_pin","vault_pin_enabled":false}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    // -- Sticker Round B: pack sync -----------------------------------

    @Test fun `sticker_packs parses the full pack set`() {
        val sha = "a".repeat(64)
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_packs","packs":[{"id":"pack-1","title":"Cats",
               "cover_file":"0.webp","created_at":1732800000000,
               "stickers":[{"file":"0.webp","emoji":"😀","size_bytes":41234,
               "sha256":"$sha"}]}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.StickerPacks::class.java)
        val pack = (frame as ServerFrame.StickerPacks).value.packs.single()
        assertThat(pack.id).isEqualTo("pack-1")
        assertThat(pack.title).isEqualTo("Cats")
        assertThat(pack.author).isNull()
        assertThat(pack.coverFile).isEqualTo("0.webp")
        assertThat(pack.stickers.single().sha256).isEqualTo(sha)
    }

    @Test fun `an empty sticker_packs set parses`() {
        val frame = ServerFrameParser.parse("""{"type":"sticker_packs","packs":[]}""")
        assertThat(frame).isInstanceOf(ServerFrame.StickerPacks::class.java)
        assertThat((frame as ServerFrame.StickerPacks).value.packs).isEmpty()
    }

    @Test fun `a sticker_packs frame with an unsafe pack id is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_packs","packs":[{"id":"../escape","title":"Cats",
               "cover_file":"0.webp","created_at":1,
               "stickers":[{"file":"0.webp","emoji":"😀","size_bytes":10}]}]}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `sticker_recents parses and an unsafe entry is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_recents","recents":[""" +
                """{"pack_id":"pack-1","file":"0.webp","emoji":"😀"},""" +
                """{"pack_id":null,"file":null,"emoji":"🔥"}],"updated_at":42}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.StickerRecents::class.java)
        val value = (frame as ServerFrame.StickerRecents).value
        assertThat(value.recents).hasSize(2)
        assertThat(value.updatedAt).isEqualTo(42L)
        val bad = ServerFrameParser.parse(
            """{"type":"sticker_recents","recents":[""" +
                """{"pack_id":"../escape","file":"0.webp","emoji":"😀"}],""" +
                """"updated_at":42}""",
        )
        assertThat(bad).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `sticker_pack_file_chunk parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_pack_file_chunk","pack_id":"pack-1","file":"0.webp",
               "offset":0,"data_base64url":"AAEC","final":false}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.StickerPackFileChunk::class.java)
        val value = (frame as ServerFrame.StickerPackFileChunk).value
        assertThat(value.packId).isEqualTo("pack-1")
        assertThat(value.file).isEqualTo("0.webp")
        assertThat(value.isFinal).isFalse()
    }

    @Test fun `a sticker_pack_file_chunk with a negative offset is Malformed`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_pack_file_chunk","pack_id":"pack-1","file":"0.webp",
               "offset":-1,"data_base64url":"AAEC","final":false}""",
        )
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `sticker_pack_file_error parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"sticker_pack_file_error","pack_id":"pack-1","file":"0.webp",
               "code":"unknown_sticker_file","message":"gone"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.StickerPackFileError::class.java)
        val value = (frame as ServerFrame.StickerPackFileError).value
        assertThat(value.code).isEqualTo("unknown_sticker_file")
    }

    @Test fun `encodeStickerPackFileRequest carries type pack and file`() {
        val json = ClientFrames.encodeStickerPackFileRequest(
            SyncProtocol.StickerPackFileRequest(packId = "pack-1", file = "0.webp"),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_file_request")
        assertThat(obj["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(obj["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
    }

    @Test fun `unknown type is Unknown not Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"future_frame","x":1}""")
        assertThat(frame).isEqualTo(ServerFrame.Unknown("future_frame"))
    }

    @Test fun `malformed json is Malformed`() {
        assertThat(ServerFrameParser.parse("not json")).isEqualTo(ServerFrame.Malformed)
        assertThat(ServerFrameParser.parse("""{"type":"challenge"""")).isEqualTo(ServerFrame.Malformed)
        assertThat(ServerFrameParser.parse("")).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `missing type is Malformed`() {
        val frame = ServerFrameParser.parse("""{"challenge":"AAECAwQ"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `wrongly shaped known frame is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"challenge"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `non object json is Malformed`() {
        assertThat(ServerFrameParser.parse("[1,2,3]")).isEqualTo(ServerFrame.Malformed)
        assertThat(ServerFrameParser.parse("42")).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `encodeAuth carries type and auth fields`() {
        val json = ClientFrames.encodeAuth(
            SyncProtocol.Auth(deviceId = "dev-1", signature = "c2lnbmF0dXJl"),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("auth")
        val auth = SyncProtocol.json.decodeFromJsonElement<SyncProtocol.Auth>(
            SyncProtocol.Auth.serializer(),
            obj,
        )
        assertThat(auth.deviceId).isEqualTo("dev-1")
        assertThat(auth.signature).isEqualTo("c2lnbmF0dXJl")
    }
}
