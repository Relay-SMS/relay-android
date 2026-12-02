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
 * Round 73 — last active / presence (boot-ping fix, send side):
 * one 15-byte last-viewed packet per send, on the handshake
 * port, under its own kind — and the radio's verdict comes back
 * unchanged. The group form sends one 31-byte packet per member,
 * with the group id handed in (the responder already resolved
 * it from the boot request).
 */
class LastViewedSenderTest {

    private val address = "+33612345678"
    private val viewedAtMs = 1_700_000_000_000L
    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    @Test
    fun `sendLastViewed sends a last-viewed packet on the handshake port`() {
        val sender = RecordingDataSmsSender()
        val lastViewed = LastViewedSender(sender)

        assertThat(lastViewed.sendLastViewed(address, subId = 3, viewedAtMs)).isTrue()
        assertThat(sender.sent).hasSize(1)
        val sent = sender.sent.single()
        assertThat(sent.address).isEqualTo(address)
        assertThat(sent.subId).isEqualTo(3)
        assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(sent.kind).isEqualTo(DataSmsKind.LAST_VIEWED)
        assertThat(LastViewedPacket.decode(sent.data)).isEqualTo(viewedAtMs)
    }

    @Test
    fun `a refused send returns false`() {
        val sender = RecordingDataSmsSender(result = false)
        val lastViewed = LastViewedSender(sender)

        assertThat(lastViewed.sendLastViewed(address, subId = null, viewedAtMs)).isFalse()
        assertThat(sender.sent).hasSize(1)
    }

    @Test
    fun `sendGroupLastViewed sends one group packet per member`() {
        val sender = RecordingDataSmsSender()
        val lastViewed = LastViewedSender(sender)

        val members = listOf("+33611111111", "+33622222222")
        assertThat(
            lastViewed.sendGroupLastViewed(members, subId = null, groupIdHex, viewedAtMs),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(sender.sent.map { it.address }).containsExactlyElementsIn(members)
        for (sent in sender.sent) {
            assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
            assertThat(sent.kind).isEqualTo(DataSmsKind.LAST_VIEWED)
            val decoded = GroupLastViewedPacket.decode(sent.data)
            assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
            assertThat(decoded?.viewedAtMs).isEqualTo(viewedAtMs)
        }
    }

    @Test
    fun `sendGroupLastViewed with no members sends nothing`() {
        val sender = RecordingDataSmsSender()
        val lastViewed = LastViewedSender(sender)

        assertThat(
            lastViewed.sendGroupLastViewed(emptyList(), subId = null, groupIdHex, viewedAtMs),
        ).isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `sendGroupLastViewed with an invalid group id sends nothing`() {
        val sender = RecordingDataSmsSender()
        val lastViewed = LastViewedSender(sender)

        assertThat(
            lastViewed.sendGroupLastViewed(
                listOf(address),
                subId = null,
                "not-hex",
                viewedAtMs,
            ),
        ).isFalse()
        assertThat(sender.sent).isEmpty()
    }
}
