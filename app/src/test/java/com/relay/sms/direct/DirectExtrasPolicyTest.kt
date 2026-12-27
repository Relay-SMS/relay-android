/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectExtrasPolicyTest {

    @Test
    fun `connected direct wins over sms fallback`() {
        assertEquals(
            DirectExtrasPolicy.Route.DIRECT,
            DirectExtrasPolicy.route(
                directEnabled = true,
                smsFallbackEnabled = false,
                connected = true,
                peerCapable = true,
            ),
        )
    }

    @Test
    fun `capable peer pauses extras when direct is down and fallback is off`() {
        assertEquals(
            DirectExtrasPolicy.Route.PAUSED,
            DirectExtrasPolicy.route(
                directEnabled = true,
                smsFallbackEnabled = false,
                connected = false,
                peerCapable = true,
            ),
        )
    }

    @Test
    fun `force enabled fallback and old peers keep sms extras`() {
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(true, true, connected = false, peerCapable = true),
        )
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(true, false, connected = false, peerCapable = false),
        )
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(false, false, connected = false, peerCapable = true),
        )
    }

    @Test
    fun `attempts are bounded by cooldown`() {
        assertTrue(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.DISCONNECTED,
                lastAttemptAtMs = 0L,
                nowMs = 1L,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.FAILED,
                lastAttemptAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
    }

    @Test
    fun `only 1 to 1 extras packets ride direct`() {
        fun packet(type: Byte) = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 1, type, 1)
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x04)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x06)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x07)))
        assertFalse(DirectExtrasPolicy.isDirectPacket(packet(0x05)))
        assertFalse(DirectExtrasPolicy.isDirectPacket(packet(0x0C)))
    }
}
