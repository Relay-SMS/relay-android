/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.sync.SyncProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test

/**
 * Gap 4c — the `send_group_read_receipt` encoder. Split out of
 * [ServerFrameParserTest]: that class sat at Detekt's LargeClass
 * threshold, and the group encoder test would have tipped it over (the
 * same split-out precedent as [ClientActionSenderReadReceiptTest]).
 */
class ClientFramesGroupReadReceiptTest {

    @Test fun `encodeSendGroupReadReceipt carries type, hub conversation id and watermark`() {
        val json = ClientFrames.encodeSendGroupReadReceipt(
            SyncProtocol.SendGroupReadReceipt("7", 1732800000000L),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("send_group_read_receipt")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
        assertThat(obj["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
    }
}
