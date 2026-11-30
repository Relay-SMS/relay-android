/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 — the `rename_conversation` frame: a linked device
 * asks the hub to rename a group. Split out of
 * [SyncProtocolTest], which is at Detekt's LargeClass
 * threshold — a separate file for the new frame, like the other
 * per-frame suites.
 */
class SyncProtocolRenameConversationTest {

    @Test fun `rename_conversation parses the conversation id and name`() {
        val parsed = SyncProtocol.parse(
            """{"type":"rename_conversation","conversation_id":"123","custom_name":"Family"}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.RenameConversation(
                SyncProtocol.RenameConversation(conversationId = "123", customName = "Family"),
            ),
        )
    }

    @Test fun `an absent custom_name parses as a clear`() {
        val parsed = SyncProtocol.parse(
            """{"type":"rename_conversation","conversation_id":"123"}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.RenameConversation(
                SyncProtocol.RenameConversation(conversationId = "123", customName = null),
            ),
        )
    }

    @Test fun `an explicit null custom_name parses as a clear`() {
        val parsed = SyncProtocol.parse(
            """{"type":"rename_conversation","conversation_id":"123","custom_name":null}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.RenameConversation(
                SyncProtocol.RenameConversation(conversationId = "123", customName = null),
            ),
        )
    }

    @Test fun `a rename without a conversation id is malformed`() {
        assertThat(
            SyncProtocol.parse("""{"type":"rename_conversation","custom_name":"Family"}"""),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `a rename with a non-string name is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"rename_conversation","conversation_id":"123","custom_name":42}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }
}
