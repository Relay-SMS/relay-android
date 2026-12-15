/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Signal gate diagnostics (2026-12-14): the reason a
 * presence/typing packet did not go out, named in precedence
 * order so the diagnostics ring separates a closed gate from
 * a refused send.
 */
class SignalGatePolicyTest {

    private fun reason(
        hasConversation: Boolean = true,
        threadClosed: Boolean = false,
        toggleOn: Boolean = true,
        carrierSafeMode: Boolean = false,
        encrypted: Boolean = true,
        cooldownUntilMs: Long = 0L,
        nowMs: Long = 1_000L,
    ): SignalGatePolicy.Reason? = SignalGatePolicy.gateReason(
        hasConversation,
        threadClosed,
        toggleOn,
        carrierSafeMode,
        encrypted,
        cooldownUntilMs,
        nowMs,
    )

    @Test
    fun `open gate has no refusal reason`() {
        assertThat(reason()).isNull()
        // An expired cooldown is an open gate.
        assertThat(reason(cooldownUntilMs = 1_000L)).isNull()
    }

    @Test
    fun `each closed gate names itself`() {
        assertThat(reason(hasConversation = false))
            .isEqualTo(SignalGatePolicy.Reason.NO_CONVERSATION)
        assertThat(reason(threadClosed = true))
            .isEqualTo(SignalGatePolicy.Reason.THREAD_CLOSED)
        assertThat(reason(toggleOn = false))
            .isEqualTo(SignalGatePolicy.Reason.TOGGLE_OFF)
        assertThat(reason(carrierSafeMode = true))
            .isEqualTo(SignalGatePolicy.Reason.CARRIER_SAFE)
        assertThat(reason(encrypted = false))
            .isEqualTo(SignalGatePolicy.Reason.NOT_ENCRYPTED)
        assertThat(reason(cooldownUntilMs = 2_000L))
            .isEqualTo(SignalGatePolicy.Reason.CARRIER_COOLDOWN)
    }

    @Test
    fun `carrier-safe outranks cooldown so the silent re-enable is named`() {
        // A fresh carrier notice sets BOTH: Carrier-safe mode
        // and the timed pause. The verdict must name
        // Carrier-safe — the one that persists after the
        // pause ends until HD & Relay signals is turned on.
        assertThat(reason(carrierSafeMode = true, cooldownUntilMs = 2_000L))
            .isEqualTo(SignalGatePolicy.Reason.CARRIER_SAFE)
    }

    @Test
    fun `outcome separates sent from refused`() {
        assertThat(SignalGatePolicy.outcomeReason(null, sent = true))
            .isEqualTo(SignalGatePolicy.Reason.SENT)
        assertThat(SignalGatePolicy.outcomeReason(null, sent = false))
            .isEqualTo(SignalGatePolicy.Reason.SEND_REFUSED)
        assertThat(
            SignalGatePolicy.outcomeReason(
                SignalGatePolicy.Reason.CARRIER_SAFE,
                sent = false,
            ),
        ).isEqualTo(SignalGatePolicy.Reason.CARRIER_SAFE)
    }
}
