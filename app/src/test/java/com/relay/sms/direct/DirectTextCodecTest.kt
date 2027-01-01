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

class DirectTextCodecTest {

    @Test
    fun `text and ack round trip`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val encoded = DirectTextCodec.encodeText(
            42L,
            1_700_000_000_000L,
            DirectTextCodec.Kind.REPLY,
            payload,
        )
        assertEquals(DirectTextCodec.TYPE_TEXT, encoded[5])
        val decoded = DirectTextCodec.decodeText(encoded)
        assertEquals(42L, decoded?.opId)
        assertEquals(1_700_000_000_000L, decoded?.sentAtMs)
        assertEquals(DirectTextCodec.Kind.REPLY, decoded?.kind)
        assertArrayEquals(payload, decoded?.payload)
        assertEquals(
            42L,
            DirectTextCodec.decodeAck(DirectTextCodec.encodeAck(42L)),
        )
        // Text, text-ack, and mutation frames are disjoint.
        assertNull(DirectTextCodec.decodeAck(encoded))
        assertNull(
            DirectTextCodec.decodeText(DirectTextCodec.encodeAck(42L)),
        )
        assertNull(DirectMutationCodec.decodeMutation(encoded))
        assertNull(
            DirectTextCodec.decodeText(
                DirectMutationCodec.encodeMutation(42L, false, payload),
            ),
        )
    }

    @Test
    fun `malformed text frames are rejected`() {
        assertNull(DirectTextCodec.decodeText(byteArrayOf(1, 2, 3)))
        val encoded = DirectTextCodec.encodeText(
            7L,
            1_700_000_000_000L,
            DirectTextCodec.Kind.IDENTIFIED,
            byteArrayOf(9),
        )
        // Unknown kind byte.
        val badKind = encoded.copyOf().also { it[22] = 3 }
        assertNull(DirectTextCodec.decodeText(badKind))
        // Header + fixed fields, no payload.
        assertNull(DirectTextCodec.decodeText(encoded.copyOf(23)))
        // Non-positive sender date.
        val badDate = encoded.copyOf().also {
            for (i in 14..21) it[i] = 0
        }
        assertNull(DirectTextCodec.decodeText(badDate))
        // Over the payload cap.
        val oversized = ByteArray(
            23 + DirectTextCodec.MAX_PAYLOAD_BYTES + 1,
        )
        encoded.copyInto(oversized, 0, 0, 23)
        assertNull(DirectTextCodec.decodeText(oversized))
        // Exactly at the cap still decodes.
        val atCap = DirectTextCodec.encodeText(
            7L,
            1_700_000_000_000L,
            DirectTextCodec.Kind.IDENTIFIED,
            ByteArray(DirectTextCodec.MAX_PAYLOAD_BYTES) { 1 },
        )
        assertEquals(
            DirectTextCodec.MAX_PAYLOAD_BYTES,
            DirectTextCodec.decodeText(atCap)?.payload?.size,
        )
    }

    @Test
    fun `text packets may ride direct and others may not`() {
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectTextCodec.encodeText(
                    1L,
                    1_700_000_000_000L,
                    DirectTextCodec.Kind.IDENTIFIED,
                    byteArrayOf(1),
                ),
            ),
        )
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectTextCodec.encodeAck(1L),
            ),
        )
        // A profile/boot type byte never rides direct (group
        // extras ride a member's open channel since 2027-01-01).
        val profile = DirectTextCodec.encodeAck(1L).also { it[5] = 0x0F }
        assertFalse(DirectExtrasPolicy.isDirectPacket(profile))
    }
}
