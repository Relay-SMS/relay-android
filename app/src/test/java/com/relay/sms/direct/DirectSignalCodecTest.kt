/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectSignalCodecTest {

    private val fingerprint = (0 until 32).joinToString(":") { "%02X".format(it) }

    private fun sdp(): String = """
        v=0
        o=- 123456 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        a=group:BUNDLE 0
        a=msid-semantic: WMS
        m=application 9 UDP/DTLS/SCTP webrtc-datachannel
        c=IN IP4 0.0.0.0
        a=ice-ufrag:AbC1
        a=ice-pwd:abcdefghijklmnopqrstuv
        a=ice-options:trickle
        a=fingerprint:sha-256 $fingerprint
        a=setup:actpass
        a=mid:0
        a=sctp-port:5000
        a=max-message-size:262144
        a=candidate:1 1 udp 2113937151 192.168.1.20 54321 typ host generation 0
        a=candidate:2 1 udp 1677729535 203.0.113.9 62000 typ srflx raddr 192.168.1.20 rport 54321
        a=candidate:3 1 tcp 1518280447 192.168.1.20 9 typ host tcptype active
        a=candidate:4 1 udp 33562367 198.51.100.4 3478 typ relay
    """.trimIndent()

    @Test
    fun `extracts only udp host and srflx candidates`() {
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 42L,
            sdp = sdp(),
        )
        assertNotNull(signal)
        assertEquals(2, signal!!.candidates.size)
        assertEquals(
            DirectSignalCodec.CandidateType.SERVER_REFLEXIVE,
            signal.candidates.first().type,
        )
    }

    @Test
    fun `compact signal round trips and rebuilds sdp`() {
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.ANSWER,
            sessionId = -7L,
            sdp = sdp(),
        )!!
        val encoded = DirectSignalCodec.encode(signal)
        assertTrue("compact signal was ${encoded.size} bytes", encoded.size < 160)
        val decoded = DirectSignalCodec.decode(encoded)
        assertEquals(signal, decoded)
        val rebuilt = DirectSignalCodec.toSdp(decoded!!)
        assertTrue(rebuilt.contains("a=ice-ufrag:AbC1"))
        assertTrue(rebuilt.contains("typ srflx"))
        assertTrue(rebuilt.contains("a=setup:actpass"))
    }

    @Test
    fun `malformed signals are rejected`() {
        assertNull(DirectSignalCodec.decode(byteArrayOf(1, 2, 3)))
        assertNull(
            DirectSignalCodec.fromSdp(
                DirectSignalCodec.Kind.OFFER,
                sessionId = 1L,
                sdp = "v=0\r\n",
            ),
        )
    }
}
