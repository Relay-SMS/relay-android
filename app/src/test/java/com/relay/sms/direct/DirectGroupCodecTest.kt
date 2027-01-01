/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Relay direct groups: fragment-set packet round trip + rejection. */
class DirectGroupCodecTest {

    @Test
    fun `fragment set round trips and ack decodes`() {
        val fragments = listOf("RLY1:abc:1/2:xyz", "RLY1:abc:2/2:uvw")
        val packet = DirectGroupCodec.encodeGroupFragments(42L, fragments)!!
        val decoded = DirectGroupCodec.decodeGroupFragments(packet)!!
        assertEquals(42L, decoded.opId)
        assertEquals(fragments, decoded.fragments)
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet))
        val ack = DirectGroupCodec.encodeAck(42L)
        assertEquals(42L, DirectGroupCodec.decodeAck(ack))
        assertTrue(DirectExtrasPolicy.isDirectPacket(ack))
        // An ack is never a fragment set and vice versa.
        assertNull(DirectGroupCodec.decodeGroupFragments(ack))
        assertNull(DirectGroupCodec.decodeAck(packet))
    }

    @Test
    fun `group extras packets are direct packets`() {
        fun packet(type: Byte) = byteArrayOf(
            0x52, 0x4C, 0x59, 0x48, 0x01, type, 0, 0, 0,
        )
        // Group typing / group read / group presence.
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x05)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x08)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x0C)))
    }

    @Test
    fun `malformed sets are rejected`() {
        assertNull(DirectGroupCodec.encodeGroupFragments(1L, emptyList()))
        assertNull(DirectGroupCodec.encodeGroupFragments(1L, listOf("")))
        assertNull(DirectGroupCodec.encodeGroupFragments(1L, listOf("a\nb")))
        val packet = DirectGroupCodec.encodeGroupFragments(1L, listOf("x"))!!
        assertNull(DirectGroupCodec.decodeGroupFragments(packet.copyOf(10)))
        val badUtf8 = packet.copyOf()
        badUtf8[badUtf8.lastIndex] = 0xFF.toByte()
        assertNull(DirectGroupCodec.decodeGroupFragments(badUtf8))
    }
}
