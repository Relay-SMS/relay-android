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
 * Round 67 — last active / presence (send side): one 7-byte
 * presence packet per send, on the handshake port, under its
 * own kind — and the radio's verdict comes back unchanged.
 */
class PresenceSenderTest {

    private val address = "+33612345678"

    @Test
    fun `VIEWING sends a presence packet on the handshake port`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender)

        assertThat(presence.sendPresence(address, subId = 3, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)
        val sent = sender.sent.single()
        assertThat(sent.address).isEqualTo(address)
        assertThat(sent.subId).isEqualTo(3)
        assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(sent.kind).isEqualTo(DataSmsKind.PRESENCE)
        assertThat(PresencePacket.decode(sent.data)).isTrue()
    }

    @Test
    fun `STOP sends a presence packet with the stopped state`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender)

        assertThat(presence.sendPresence(address, subId = null, viewing = false)).isTrue()
        assertThat(sender.sent).hasSize(1)
        assertThat(PresencePacket.decode(sender.sent.single().data)).isFalse()
    }

    @Test
    fun `a refused send returns false`() {
        val sender = RecordingDataSmsSender(result = false)
        val presence = PresenceSender(sender)

        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isFalse()
        // The attempt was still recorded by the fake: the caller
        // decides what a refused send means (the ViewModel leaves
        // its signal inactive, so the next trigger retries).
        assertThat(sender.sent).hasSize(1)
    }
}
