/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * The conversation-state wire frames split out of
 * [SyncProtocolTest] (Detekt LargeClass): Vault move and
 * the `in_vault` row flag, the disappearing timer, and
 * the reaction / pinned-message actions.
 */
class SyncProtocolConversationStateTest {

    @Test fun `set_vault parses both directions and requires a value`() {
        assertThat(SyncProtocol.parse("""{"type":"set_vault","conversation_id":"123","value":true}"""))
            .isEqualTo(
                SyncProtocol.Parsed.SetVault(SyncProtocol.SetVault(conversationId = "123", value = true)),
            )
        // Vault conversation sync — move-out rides the same frame.
        assertThat(SyncProtocol.parse("""{"type":"set_vault","conversation_id":"123","value":false}"""))
            .isEqualTo(
                SyncProtocol.Parsed.SetVault(SyncProtocol.SetVault(conversationId = "123", value = false)),
            )
        assertThat(SyncProtocol.parse("""{"type":"set_vault","conversation_id":"123"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `conversation in_vault encodes when in and is absent when out`() {
        val inside = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(
                sampleConversation(id = 123).copy(inVault = true),
            ),
        )
        val insideRow = Json.parseToJsonElement(inside).jsonObject["conversation"]!!.jsonObject
        assertThat(insideRow["in_vault"]?.jsonPrimitive?.content).isEqualTo("true")

        val outside = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(sampleConversation(id = 123)),
        )
        val outsideRow = Json.parseToJsonElement(outside).jsonObject["conversation"]!!.jsonObject
        assertThat(outsideRow.containsKey("in_vault")).isFalse()
        // An older hub's frame (no field) decodes as not in the Vault.
        val decoded = SyncProtocol.json.decodeFromString<SyncedConversation>(
            outsideRow.toString(),
        )
        assertThat(decoded.inVault).isFalse()
    }

    @Test fun `set_pin without a value is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"set_pin","conversation_id":"123"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_disappearing_timer parses a duration, off, and an absent timer as off`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_disappearing_timer","conversation_id":"123","timer_ms":3600000}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisappearingTimer(
                SyncProtocol.SetDisappearingTimer(conversationId = "123", timerMs = 3_600_000L),
            ),
        )
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_disappearing_timer","conversation_id":"123","timer_ms":0}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisappearingTimer(
                SyncProtocol.SetDisappearingTimer(conversationId = "123", timerMs = 0L),
            ),
        )
        // Absent reads as off, like the conversation field.
        assertThat(
            SyncProtocol.parse("""{"type":"set_disappearing_timer","conversation_id":"123"}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.SetDisappearingTimer(
                SyncProtocol.SetDisappearingTimer(conversationId = "123", timerMs = 0L),
            ),
        )
        assertThat(
            SyncProtocol.parse("""{"type":"set_disappearing_timer","timer_ms":3600000}"""),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `conversation disappearing_timer_ms encodes when on and is absent when off`() {
        val on = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(
                sampleConversation(id = 123).copy(disappearingTimerMs = 3_600_000L),
            ),
        )
        val onRow = Json.parseToJsonElement(on).jsonObject["conversation"]!!.jsonObject
        assertThat(onRow["disappearing_timer_ms"]?.jsonPrimitive?.content).isEqualTo("3600000")

        val off = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(sampleConversation(id = 123)),
        )
        val offRow = Json.parseToJsonElement(off).jsonObject["conversation"]!!.jsonObject
        assertThat(offRow.containsKey("disappearing_timer_ms")).isFalse()
        // An older hub's frame (no field) decodes as off.
        val decoded = SyncProtocol.json.decodeFromString<SyncedConversation>(
            offRow.toString(),
        )
        assertThat(decoded.disappearingTimerMs).isEqualTo(0L)
    }

    @Test fun `set_reaction parses an emoji and a removal`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_reaction","conversation_id":"123","message_id":"789","emoji":"❤️"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetReaction(
                SyncProtocol.SetReaction(conversationId = "123", messageId = "789", emoji = "❤️"),
            ),
        )
        // Removal: explicit null and absent are the same — both parse to null.
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_reaction","conversation_id":"123","message_id":"789","emoji":null}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetReaction(
                SyncProtocol.SetReaction(conversationId = "123", messageId = "789", emoji = null),
            ),
        )
        assertThat(
            SyncProtocol.parse("""{"type":"set_reaction","conversation_id":"123","message_id":"789"}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.SetReaction(
                SyncProtocol.SetReaction(conversationId = "123", messageId = "789", emoji = null),
            ),
        )
    }

    @Test fun `set_pinned_message parses a pin and an unpin`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_pinned_message","conversation_id":"123","message_id":"789"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetPinnedMessage(
                SyncProtocol.SetPinnedMessage(conversationId = "123", messageId = "789"),
            ),
        )
        assertThat(
            SyncProtocol.parse("""{"type":"set_pinned_message","conversation_id":"123","message_id":null}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.SetPinnedMessage(
                SyncProtocol.SetPinnedMessage(conversationId = "123", messageId = null),
            ),
        )
    }
}
