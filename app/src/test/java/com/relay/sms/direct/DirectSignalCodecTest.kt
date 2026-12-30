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

    private fun sdpWithCandidates(candidates: List<String>): String =
        sdp().lines()
            .filterNot { it.startsWith("a=candidate:") }
            .plus(candidates)
            .joinToString("\n")

    @Test
    fun `candidate cap keeps host and srflx diversity`() {
        // Six srflx candidates would crowd out every host
        // candidate under a plain first-four take.
        val candidates = (1..6).map { index ->
            "a=candidate:$index 1 udp ${1_600_000_000 - index} " +
                "203.0.113.$index 6200$index typ srflx"
        } + (1..3).map { index ->
            "a=candidate:${10 + index} 1 udp ${2_100_000_000 - index} " +
                "192.168.1.2$index 5432$index typ host"
        }
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
        )!!
        assertEquals(4, signal.candidates.size)
        assertEquals(
            2,
            signal.candidates.count {
                it.type == DirectSignalCodec.CandidateType.SERVER_REFLEXIVE
            },
        )
        assertEquals(
            2,
            signal.candidates.count {
                it.type == DirectSignalCodec.CandidateType.HOST
            },
        )
        assertTrue(DirectSignalCodec.encode(signal).size <= 132)
    }

    @Test
    fun `ipv6 candidates respect the two fragment byte budget`() {
        val candidates = (1..4).map { index ->
            "a=candidate:$index 1 udp ${1_600_000_000 - index} " +
                "2001:db8::$index 6200$index typ srflx"
        } + (1..4).map { index ->
            "a=candidate:${10 + index} 1 udp ${2_100_000_000 - index} " +
                "fd00::$index 5432$index typ host"
        }
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
        )!!
        assertTrue(signal.candidates.size in 1..4)
        assertTrue(
            "encoded ${DirectSignalCodec.encode(signal).size} bytes",
            DirectSignalCodec.encode(signal).size <= 132,
        )
        assertTrue(
            signal.candidates.any {
                it.type == DirectSignalCodec.CandidateType.SERVER_REFLEXIVE
            },
        )
        assertTrue(
            signal.candidates.any {
                it.type == DirectSignalCodec.CandidateType.HOST
            },
        )
    }

    @Test
    fun `legacy six candidate signals still decode`() {
        val legacy = DirectSignalCodec.Signal(
            kind = DirectSignalCodec.Kind.OFFER,
            sessionId = 9L,
            iceUfrag = "AbC1",
            icePassword = "abcdefghijklmnopqrstuv",
            fingerprint = ByteArray(32),
            setup = "actpass",
            candidates = (1..6).map { index ->
                DirectSignalCodec.Candidate(
                    type = DirectSignalCodec.CandidateType.HOST,
                    address = "192.168.1.2$index",
                    port = 54320 + index,
                    priority = 2_100_000_000L - index,
                )
            },
        )
        assertEquals(
            legacy,
            DirectSignalCodec.decode(DirectSignalCodec.encode(legacy)),
        )
    }

    @Test
    fun `capped selection reports omitted and expanded includes sixth`() {
        val candidates = (1..6).map { index ->
            "a=candidate:$index 1 udp ${1_600_000_000 - index} " +
                "203.0.113.$index 6200$index typ srflx"
        } + (1..3).map { index ->
            "a=candidate:${10 + index} 1 udp ${2_100_000_000 - index} " +
                "192.168.1.2$index 5432$index typ host"
        }
        val capped = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
        )!!
        assertEquals(4, capped.candidates.size)
        assertEquals(5, capped.omittedCandidates)
        val expanded = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
            expanded = true,
        )!!
        assertEquals(6, expanded.candidates.size)
        assertEquals(3, expanded.omittedCandidates)
        // Expanded still round-trips; omitted is local
        // metadata and is not encoded.
        assertEquals(
            expanded.candidates,
            DirectSignalCodec.decode(
                DirectSignalCodec.encode(expanded),
            )!!.candidates,
        )
    }

    @Test
    fun `expanded ipv6 selection may exceed two fragment budget`() {
        val candidates = (1..4).map { index ->
            "a=candidate:$index 1 udp ${1_600_000_000 - index} " +
                "2001:db8::$index 6200$index typ srflx"
        } + (1..4).map { index ->
            "a=candidate:${10 + index} 1 udp ${2_100_000_000 - index} " +
                "fd00::$index 5432$index typ host"
        }
        val expanded = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
            expanded = true,
        )!!
        assertEquals(6, expanded.candidates.size)
        assertTrue(DirectSignalCodec.encode(expanded).size > 132)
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
