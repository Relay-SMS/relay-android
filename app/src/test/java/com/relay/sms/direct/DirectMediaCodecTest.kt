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

class DirectMediaCodecTest {

    private fun part(
        name: String = "relay-media-0123456789abcdef.bin",
        totalBytes: Int = 100_000,
        keyPayload: ByteArray = byteArrayOf(1, 2, 3),
    ) = DirectMediaCodec.Part(name, totalBytes, keyPayload)

    @Test
    fun `begin data ack cancel round trip`() {
        val begin = DirectMediaCodec.Begin(
            opId = 42L,
            sentAtMs = 1_700_000_000_000L,
            parts = listOf(
                part(),
                part(
                    name = "relay-media-fedcba9876543210.bin",
                    totalBytes = 5,
                    keyPayload = ByteArray(0),
                ),
            ),
        )
        val encoded = DirectMediaCodec.encodeBegin(begin)
        assertEquals(DirectMediaCodec.TYPE_BEGIN, encoded[5])
        assertTrue(DirectMediaCodec.isMediaPacket(encoded))
        assertTrue(DirectExtrasPolicy.isDirectPacket(encoded))
        val decoded = DirectMediaCodec.decodeBegin(encoded)
        assertEquals(42L, decoded?.opId)
        assertEquals(1_700_000_000_000L, decoded?.sentAtMs)
        assertEquals(2, decoded?.parts?.size)
        assertEquals(100_005, decoded?.totalBytes)
        assertArrayEquals(byteArrayOf(1, 2, 3), decoded?.parts?.get(0)?.keyPayload)
        assertEquals(0, decoded?.parts?.get(1)?.keyPayload?.size)

        val data = DirectMediaCodec.decodeData(
            DirectMediaCodec.encodeData(42L, 1, 16_384, byteArrayOf(9, 8)),
        )
        assertEquals(42L, data?.opId)
        assertEquals(1, data?.partIndex)
        assertEquals(16_384, data?.offset)
        assertArrayEquals(byteArrayOf(9, 8), data?.bytes)

        val ack = DirectMediaCodec.decodeAck(
            DirectMediaCodec.encodeAck(
                42L,
                DirectMediaCodec.AckPhase.BEGIN,
                DirectMediaCodec.AckStatus.ALREADY_HAVE,
            ),
        )
        assertEquals(DirectMediaCodec.AckPhase.BEGIN, ack?.phase)
        assertEquals(DirectMediaCodec.AckStatus.ALREADY_HAVE, ack?.status)
        assertEquals(
            42L,
            DirectMediaCodec.decodeCancel(DirectMediaCodec.encodeCancel(42L)),
        )
    }

    @Test
    fun `malformed begins are refused`() {
        val good = DirectMediaCodec.encodeBegin(
            DirectMediaCodec.Begin(1L, 1_000L, listOf(part())),
        )
        // Truncated, trailing garbage, wrong type.
        assertNull(DirectMediaCodec.decodeBegin(good.copyOf(good.size - 1)))
        assertNull(DirectMediaCodec.decodeBegin(good + byteArrayOf(0)))
        assertNull(
            DirectMediaCodec.decodeBegin(
                DirectMediaCodec.encodeData(1L, 0, 0, byteArrayOf(1)),
            ),
        )
        // A part name that is not a relay-media ciphertext name.
        assertFalse(DirectMediaCodec.isPartName("photo.jpg"))
        assertFalse(DirectMediaCodec.isPartName("relay-media-XYZ.bin"))
        assertFalse(
            DirectMediaCodec.isPartName("../relay-media-0123456789abcdef.bin"),
        )
    }

    @Test
    fun `oversize declarations are refused at encode`() {
        val tooBig = DirectMediaCodec.Begin(
            1L,
            1_000L,
            listOf(part(totalBytes = DirectMediaCodec.MAX_PART_BYTES + 1)),
        )
        assertTrue(
            runCatching { DirectMediaCodec.encodeBegin(tooBig) }.isFailure,
        )
        val keyTooBig = DirectMediaCodec.Begin(
            1L,
            1_000L,
            listOf(
                part(
                    keyPayload = ByteArray(
                        DirectMediaCodec.MAX_KEY_PAYLOAD_BYTES + 1,
                    ),
                ),
            ),
        )
        assertTrue(
            runCatching { DirectMediaCodec.encodeBegin(keyTooBig) }.isFailure,
        )
    }

    @Test
    fun `eligibility never starts in carrier-safe blocked or client mode`() {
        fun eligible(
            directEnabled: Boolean = true,
            clientMode: Boolean = false,
            peerBlocked: Boolean = false,
            capable: Boolean = true,
            connected: Boolean = false,
            mayStart: Boolean = true,
        ) = DirectMediaPolicy.eligible(
            directEnabled,
            clientMode,
            peerBlocked,
            capable,
            connected,
            mayStart,
        )
        assertTrue(eligible())
        assertTrue(eligible(connected = true, mayStart = false))
        assertFalse(eligible(mayStart = false))
        assertFalse(eligible(peerBlocked = true, connected = true))
        assertFalse(eligible(clientMode = true, connected = true))
        assertFalse(eligible(directEnabled = false, connected = true))
        assertFalse(eligible(capable = false, connected = true))
    }

    @Test
    fun `notice dedupe window`() {
        assertTrue(DirectMediaPolicy.noticeDue(0L, 1_000L))
        assertFalse(
            DirectMediaPolicy.noticeDue(
                1_000L,
                1_000L + DirectMediaPolicy.NOTICE_DEDUPE_MS - 1,
            ),
        )
        assertTrue(
            DirectMediaPolicy.noticeDue(
                1_000L,
                1_000L + DirectMediaPolicy.NOTICE_DEDUPE_MS,
            ),
        )
    }
}
