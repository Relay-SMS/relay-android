/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectKeepaliveCodecTest {

    @Test
    fun `ping and pong round trip and stay disjoint`() {
        val ping = DirectKeepaliveCodec.encodePing(7L)
        val pong = DirectKeepaliveCodec.encodePong(7L)
        assertEquals(7L, DirectKeepaliveCodec.decodePing(ping))
        assertEquals(7L, DirectKeepaliveCodec.decodePong(pong))
        assertNull(DirectKeepaliveCodec.decodePong(ping))
        assertNull(DirectKeepaliveCodec.decodePing(pong))
    }

    @Test
    fun `malformed frames are dropped`() {
        assertNull(DirectKeepaliveCodec.decodePing(ByteArray(0)))
        assertNull(
            DirectKeepaliveCodec.decodePing(
                DirectKeepaliveCodec.encodePing(1L).copyOf(10),
            ),
        )
        val wrongMagic = DirectKeepaliveCodec.encodePing(1L)
            .also { it[0] = 0 }
        assertNull(DirectKeepaliveCodec.decodePing(wrongMagic))
        val wrongVersion = DirectKeepaliveCodec.encodePong(1L)
            .also { it[4] = 2 }
        assertNull(DirectKeepaliveCodec.decodePong(wrongVersion))
    }

    @Test
    fun `keepalive frames pass the direct packet gate`() {
        // The receiver gate must let ping/pong reach the
        // keepalive handler; an older build's gate drops
        // the unknown types, which is the harmless case.
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectKeepaliveCodec.encodePing(1L),
            ),
        )
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectKeepaliveCodec.encodePong(1L),
            ),
        )
        assertFalse(
            DirectExtrasPolicy.isDirectPacket(
                byteArrayOf(0x52, 0x4C, 0x59, 0x48, 1, 0x7F, 1),
            ),
        )
    }
}
