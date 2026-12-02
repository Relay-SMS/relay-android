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
import org.junit.jupiter.api.Test

/**
 * Gap 8 — the `set_e2e_verified` / `retry_e2e_probe` encoders:
 * the address (+ flag / method) ride the hub's own frame shapes,
 * and a null method is omitted (`encodeDefaults = false`), which
 * the hub reads as `"standard"`.
 *
 * Display-settings sync — the `set_display_setting` encoder:
 * the setting key + the value (a boolean for the two toggles, 1
 * or 2 for `preview_lines`) ride the hub's own frame shape.
 */
class ClientFramesE2eTest {

    @Test fun `encodeSetE2eVerified carries type, address and the verified flag`() {
        val json = ClientFrames.encodeSetE2eVerified(
            SyncProtocol.SetE2eVerified("+33612345678", true),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("set_e2e_verified")
        assertThat(obj["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(obj["verified"]?.jsonPrimitive?.content).isEqualTo("true")
    }

    @Test fun `encodeSetE2eVerified carries an unverify too`() {
        val json = ClientFrames.encodeSetE2eVerified(
            SyncProtocol.SetE2eVerified("+33612345678", false),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["verified"]?.jsonPrimitive?.content).isEqualTo("false")
    }

    @Test fun `encodeRetryE2eProbe carries type, address and method`() {
        val json = ClientFrames.encodeRetryE2eProbe(
            SyncProtocol.RetryE2eProbe("+33612345678", SyncProtocol.RetryE2eProbe.METHOD_ALTERNATE),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("retry_e2e_probe")
        assertThat(obj["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(obj["method"]?.jsonPrimitive?.content).isEqualTo("alternate")
    }

    @Test fun `encodeRetryE2eProbe omits a null method`() {
        val json = ClientFrames.encodeRetryE2eProbe(
            SyncProtocol.RetryE2eProbe("+33612345678", null),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("retry_e2e_probe")
        assertThat(obj["address"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(obj.containsKey("method")).isFalse()
    }

    // -- Display-settings sync: set_display_setting ------------------

    @Test fun `encodeSetDisplaySetting carries type, setting and a toggle value`() {
        val json = ClientFrames.encodeSetDisplaySetting(
            SyncProtocol.SetDisplaySetting.forToggle("show_categories", false),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("set_display_setting")
        assertThat(obj["setting"]?.jsonPrimitive?.content).isEqualTo("show_categories")
        assertThat(obj["value"]?.jsonPrimitive?.content).isEqualTo("false")
    }

    @Test fun `encodeSetDisplaySetting carries preview_lines as a number`() {
        val json = ClientFrames.encodeSetDisplaySetting(
            SyncProtocol.SetDisplaySetting.forPreviewLines(1),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("set_display_setting")
        assertThat(obj["setting"]?.jsonPrimitive?.content).isEqualTo("preview_lines")
        assertThat(obj["value"]?.jsonPrimitive?.content).isEqualTo("1")
    }
}
