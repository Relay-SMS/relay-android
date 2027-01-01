/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMutationCodecTest {

    @Test
    fun `mutation and ack round trip`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val encoded = DirectMutationCodec.encodeMutation(42L, true, payload)
        val decoded = DirectMutationCodec.decodeMutation(encoded)
        assertEquals(42L, decoded?.opId)
        assertEquals(true, decoded?.isDelete)
        assertArrayEquals(payload, decoded?.payload)
        assertEquals(
            42L,
            DirectMutationCodec.decodeAck(
                DirectMutationCodec.encodeAck(42L),
            ),
        )
        // Mutation and ack frames are disjoint.
        assertNull(DirectMutationCodec.decodeAck(encoded))
        assertNull(
            DirectMutationCodec.decodeMutation(
                DirectMutationCodec.encodeAck(42L),
            ),
        )
    }

    @Test
    fun `malformed mutation frames are rejected`() {
        assertNull(DirectMutationCodec.decodeMutation(byteArrayOf(1, 2, 3)))
        val encoded = DirectMutationCodec.encodeMutation(
            7L,
            false,
            byteArrayOf(9),
        )
        val badFlag = encoded.copyOf().also { it[14] = 3 }
        assertNull(DirectMutationCodec.decodeMutation(badFlag))
        assertNull(
            DirectMutationCodec.decodeMutation(encoded.copyOf(14)),
        )
    }

    @Test
    fun `mutation packets may ride direct and others may not`() {
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectMutationCodec.encodeMutation(1L, false, byteArrayOf(1)),
            ),
        )
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectMutationCodec.encodeAck(1L),
            ),
        )
        // Profile (0x0F) stays on SMS; group presence (0x0C)
        // rides a member's open channel since 2027-01-01.
        val profile = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 1, 0x0F, 1)
        assertFalse(DirectExtrasPolicy.isDirectPacket(profile))
    }
}
