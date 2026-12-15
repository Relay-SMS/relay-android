/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.settings

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-15: Carrier-safe pauses automatic Relay
 * traffic only — it never turns off HD photos & videos.
 * The HD toggle is the user's alone (limited-data plans
 * turn it off themselves).
 */
class SendingSettingsCarrierSafeTest {

    @Test
    fun `carrier-safe does not disable HD`() {
        val settings = SendingSettings(
            chunkedHdSending = true,
            carrierSafeMode = true,
        )
        assertThat(settings.effectiveChunkedHdSending).isTrue()
    }

    @Test
    fun `HD off stays off regardless of carrier-safe`() {
        assertThat(
            SendingSettings(
                chunkedHdSending = false,
                carrierSafeMode = false,
            ).effectiveChunkedHdSending,
        ).isFalse()
        assertThat(
            SendingSettings(
                chunkedHdSending = false,
                carrierSafeMode = true,
            ).effectiveChunkedHdSending,
        ).isFalse()
    }
}
