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

class DirectReactionCodecTest {

    @Test
    fun `reaction and ack round trip`() {
        val tapback = "Liked \"hello\""
        val encoded = DirectReactionCodec.encodeReaction(42L, 1_700_000_000_000L, tapback)
        val decoded = DirectReactionCodec.decodeReaction(encoded)
        assertEquals(42L, decoded?.opId)
        assertEquals(1_700_000_000_000L, decoded?.sentAtMs)
        assertEquals(tapback, decoded?.tapbackBody)
        assertEquals(
            42L,
            DirectReactionCodec.decodeAck(
                DirectReactionCodec.encodeAck(42L),
            ),
        )
        // Reaction and ack frames are disjoint, and neither
        // decodes as a mutation (an older build drops both).
        assertNull(DirectReactionCodec.decodeAck(encoded))
        assertNull(
            DirectReactionCodec.decodeReaction(
                DirectReactionCodec.encodeAck(42L),
            ),
        )
        assertNull(DirectMutationCodec.decodeMutation(encoded))
    }

    @Test
    fun `removal tapback round trips`() {
        val encoded = DirectReactionCodec.encodeReaction(
            7L,
            5L,
            "Removed a like from \"hello\"",
        )
        assertEquals(
            "Removed a like from \"hello\"",
            DirectReactionCodec.decodeReaction(encoded)?.tapbackBody,
        )
    }

    @Test
    fun `malformed reaction frames are rejected`() {
        assertNull(DirectReactionCodec.decodeReaction(byteArrayOf(1, 2, 3)))
        val encoded = DirectReactionCodec.encodeReaction(7L, 5L, "Liked \"x\"")
        // Truncated before the body.
        assertNull(DirectReactionCodec.decodeReaction(encoded.copyOf(22)))
        // Invalid UTF-8 body.
        val badUtf8 = encoded.copyOf().also { it[it.size - 1] = 0xFF.toByte() }
        assertNull(DirectReactionCodec.decodeReaction(badUtf8))
        // Blank body.
        val blank = DirectReactionCodec.encodeReaction(7L, 5L, "x")
            .also { it[it.size - 1] = ' '.code.toByte() }
        assertNull(DirectReactionCodec.decodeReaction(blank))
    }

    @Test
    fun `reaction packets may ride direct and others may not`() {
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectReactionCodec.encodeReaction(1L, 2L, "Liked \"x\""),
            ),
        )
        assertTrue(
            DirectExtrasPolicy.isDirectPacket(
                DirectReactionCodec.encodeAck(1L),
            ),
        )
        // Profile (0x0F) never rides direct. (0x1F was the
        // unknown example here until group fragments took it.)
        assertFalse(
            DirectExtrasPolicy.isDirectPacket(
                byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01, 0x0F),
            ),
        )
    }
}
