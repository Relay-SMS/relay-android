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
    fun `dual stack selection keeps ipv4 host and srflx`() {
        // LTE + VPN into the home router, peer on home
        // Wi-Fi (2026-12-30): libwebrtc ranks IPv6 first
        // and each IPv6 candidate costs twice the bytes,
        // so type-only interleave spent the whole budget
        // on srflx-IPv6 + host-IPv6 and never signaled
        // the IPv4 tunnel/LAN host pair that actually
        // routes (the srflx pair needs NAT hairpin at
        // the router). Family diversity must keep an
        // IPv4 srflx and host, with one IPv6 candidate
        // still riding along, inside the byte budget.
        val candidates = listOf(
            "a=candidate:1 1 udp 1686052607 2001:db8::1 " +
                "62001 typ srflx",
            "a=candidate:2 1 udp 2122260223 2001:db8::2 " +
                "54321 typ host",
            "a=candidate:3 1 udp 1677729535 203.0.113.9 " +
                "62002 typ srflx",
            "a=candidate:4 1 udp 2113937151 10.6.0.2 " +
                "54322 typ host",
        )
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
        )!!
        val addresses = signal.candidates.map { it.address }
        assertTrue(addresses.contains("203.0.113.9"))
        assertTrue(addresses.contains("10.6.0.2"))
        assertTrue(addresses.any { ':' in it })
        assertTrue(DirectSignalCodec.encode(signal).size <= 132)
    }

    @Test
    fun `preferred tunnel host is sent first despite priority`() {
        // The VPN interface ranks below the underlying
        // cellular network in libwebrtc priority, so the
        // tunnel host is the lowest-priority host here —
        // and the only one the home-LAN peer can route
        // to. Naming it preferred sends it first, the
        // same tunnel-first rule linked-device dialing
        // uses.
        val candidates = listOf(
            "a=candidate:1 1 udp 1686052607 2001:db8::1 " +
                "62001 typ srflx",
            "a=candidate:2 1 udp 2122260223 2001:db8::2 " +
                "54321 typ host",
            "a=candidate:3 1 udp 1677729535 198.51.100.7 " +
                "62002 typ srflx",
            "a=candidate:4 1 udp 2113937151 192.0.0.2 " +
                "54322 typ host",
            "a=candidate:5 1 udp 2013266431 10.6.0.2 " +
                "54323 typ host",
        )
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
            preferredHostAddress = "10.6.0.2",
        )!!
        assertEquals("10.6.0.2", signal.candidates.first().address)
        assertTrue(signal.preferredHostGathered)
        assertTrue(signal.preferredHostSent)
        assertTrue(DirectSignalCodec.encode(signal).size <= 132)
    }

    @Test
    fun `preferred host not gathered is reported as such`() {
        // Tunnel up but no host candidate on it: selection
        // runs as without a preference, and the metadata
        // says not-gathered rather than dropped.
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 42L,
            sdp = sdp(),
            preferredHostAddress = "10.6.0.2",
        )!!
        assertEquals(2, signal.candidates.size)
        assertTrue(!signal.preferredHostGathered)
        assertTrue(!signal.preferredHostSent)
    }

    @Test
    fun `ipv6 only selection is unchanged`() {
        val candidates = listOf(
            "a=candidate:1 1 udp 1686052607 2001:db8::1 " +
                "62001 typ srflx",
            "a=candidate:2 1 udp 2122260223 2001:db8::2 " +
                "54321 typ host",
        )
        val signal = DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId = 1L,
            sdp = sdpWithCandidates(candidates),
        )!!
        assertEquals(2, signal.candidates.size)
        assertEquals(
            DirectSignalCodec.CandidateType.SERVER_REFLEXIVE,
            signal.candidates.first().type,
        )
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
