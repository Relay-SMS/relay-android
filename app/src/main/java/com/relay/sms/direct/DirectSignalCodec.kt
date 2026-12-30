/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * Compact WebRTC signaling for the 1:1 direct-extras slice.
 *
 * A full data-channel SDP is mostly fixed template. Sending it
 * verbatim over encrypted SMS would spend many segments on
 * boilerplate, so only the per-session values travel: ICE
 * ufrag/password, the DTLS fingerprint, setup role, and a
 * bounded set of UDP host/server-reflexive candidates. Both
 * sides rebuild the same template locally. The payload itself
 * is Olm-encrypted by the caller; IP addresses and the
 * fingerprint never travel in clear SMS.
 *
 * Candidates are gathered before signaling (no trickle): one
 * offer and one answer, each normally two SMS fragments with
 * the candidates a phone actually produces. Relay/TURN
 * candidates are deliberately not accepted in this slice.
 */
object DirectSignalCodec {

    enum class Kind(val code: Byte) {
        OFFER(1),
        ANSWER(2),
        ;

        companion object {
            fun fromCode(code: Byte): Kind? = entries.firstOrNull { it.code == code }
        }
    }

    enum class CandidateType(val code: Byte, val sdpName: String) {
        HOST(1, "host"),
        SERVER_REFLEXIVE(2, "srflx"),
        ;

        companion object {
            fun fromCode(code: Byte): CandidateType? =
                entries.firstOrNull { it.code == code }

            fun fromSdpName(name: String): CandidateType? =
                entries.firstOrNull { it.sdpName == name }
        }
    }

    data class Candidate(
        val type: CandidateType,
        val address: String,
        val port: Int,
        val priority: Long,
    )

    data class Signal(
        val kind: Kind,
        val sessionId: Long,
        val iceUfrag: String,
        val icePassword: String,
        val fingerprint: ByteArray,
        val setup: String,
        val candidates: List<Candidate>,
        // Local metadata only, never encoded: how many
        // gathered candidates selection left out. A setup
        // failure with omitted candidates arms the one
        // expanded retry (Kristin, 2026-12-29).
        val omittedCandidates: Int = 0,
        // Local metadata only, never encoded: whether the
        // preferred (VPN tunnel) host address the caller
        // named was among the gathered candidates, and
        // whether selection sent it. Both false also when
        // no preferred address was named; the caller knows
        // which case it is in. This is the evidence that
        // tells "libwebrtc never gathered the tunnel
        // interface" apart from "selection dropped it"
        // (LTE + VPN direct failure, 2026-12-30).
        val preferredHostGathered: Boolean = false,
        val preferredHostSent: Boolean = false,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Signal) return false
            return kind == other.kind &&
                sessionId == other.sessionId &&
                iceUfrag == other.iceUfrag &&
                icePassword == other.icePassword &&
                fingerprint.contentEquals(other.fingerprint) &&
                setup == other.setup &&
                candidates == other.candidates
        }

        override fun hashCode(): Int {
            var result = kind.hashCode()
            result = 31 * result + sessionId.hashCode()
            result = 31 * result + iceUfrag.hashCode()
            result = 31 * result + icePassword.hashCode()
            result = 31 * result + fingerprint.contentHashCode()
            result = 31 * result + setup.hashCode()
            result = 31 * result + candidates.hashCode()
            return result
        }
    }

    private const val MAGIC: Byte = 0xD1.toByte()
    private const val VERSION: Byte = 1
    private const val FINGERPRINT_BYTES = 32

    /**
     * Candidates we send. Four IPv4 candidates keep the whole
     * signal inside two SMS fragments after Olm overhead;
     * six could spill to a third fragment. Selection also
     * enforces [MAX_SIGNAL_PLAINTEXT_BYTES] because IPv6
     * candidates are twice the size of IPv4 ones.
     */
    private const val MAX_CANDIDATES_SENT = 4

    /** Older builds may still send six; receiving is free. */
    private const val MAX_CANDIDATES_RECEIVED = 6

    /**
     * Expanded-retry cap: after a capped setup fails with
     * candidates omitted, one retry may include the 5th/6th
     * candidates and spend a third fragment. Rare by
     * construction — see DirectExtrasPolicy.
     */
    private const val MAX_CANDIDATES_EXPANDED = 6

    /**
     * Plaintext budget for a two-fragment signal: two
     * fragments carry 213 payload bytes and the Olm envelope
     * takes roughly 75, leaving about 138. Kept a few bytes
     * under that so envelope variance cannot spill a third
     * fragment.
     */
    private const val MAX_SIGNAL_PLAINTEXT_BYTES = 132
    private const val MAX_UFRAG_CHARS = 32
    private const val MAX_PASSWORD_CHARS = 64
    private val SETUPS = setOf("actpass", "active", "passive")

    /** Extracts the compact signal from a gathered local SDP. */
    // Guard-clause shape: one early return per malformed field.
    @Suppress("ReturnCount")
    fun fromSdp(
        kind: Kind,
        sessionId: Long,
        sdp: String,
        expanded: Boolean = false,
        // The host address on the interface the caller
        // knows is reachable when a VPN tunnel is the
        // default route (the tunnel address — the same
        // address linked-device dialing advertises, see
        // VpnAddressProvider). Selection sends that host
        // candidate first; null when no tunnel is up.
        preferredHostAddress: String? = null,
    ): Signal? {
        val lines = sdp.lineSequence().map { it.trim() }.toList()
        fun attribute(name: String): String? = lines.firstOrNull {
            it.startsWith("a=$name:")
        }?.substringAfter("a=$name:")?.trim()?.takeIf { it.isNotEmpty() }

        val ufrag = attribute("ice-ufrag") ?: return null
        val password = attribute("ice-pwd") ?: return null
        val fingerprintText = attribute("fingerprint") ?: return null
        val setup = attribute("setup") ?: return null
        if (ufrag.length > MAX_UFRAG_CHARS || password.length > MAX_PASSWORD_CHARS) {
            return null
        }
        if (setup !in SETUPS) return null
        val fingerprint = parseFingerprint(fingerprintText) ?: return null
        val gathered = lines
            .filter { it.startsWith("a=candidate:") }
            .mapNotNull { parseCandidate(it.removePrefix("a=candidate:")) }
            .distinctBy { Triple(it.type, it.address, it.port) }
        val candidates = selectCandidates(
            gathered,
            ufrag,
            password,
            expanded,
            preferredHostAddress,
        )
        if (candidates.isEmpty()) return null
        fun isPreferred(candidate: Candidate): Boolean =
            preferredHostAddress != null &&
                candidate.type == CandidateType.HOST &&
                candidate.address == preferredHostAddress
        return Signal(
            kind,
            sessionId,
            ufrag,
            password,
            fingerprint,
            setup,
            candidates,
            omittedCandidates = gathered.size - candidates.size,
            preferredHostGathered = gathered.any(::isPreferred),
            preferredHostSent = candidates.any(::isPreferred),
        )
    }

    /**
     * Picks at most [MAX_CANDIDATES_SENT] candidates inside
     * the two-fragment byte budget, preserving type AND
     * address-family diversity. Buckets interleave in the
     * order srflx-IPv4, host-IPv4, srflx-IPv6, host-IPv6
     * (best priority first within each bucket), so a phone
     * with many interfaces cannot crowd out the only srflx
     * candidate (needed off-LAN) or every host candidate
     * (needed on-LAN/VPN).
     *
     * Family diversity is load-bearing, not cosmetic
     * (LTE + VPN failure, 2026-12-30): libwebrtc ranks
     * IPv6 above IPv4 and a VPN interface below the
     * underlying cellular one, and an IPv6 candidate costs
     * twice the bytes of an IPv4 one (24 vs 12). Under
     * type-only interleave a dual-stack phone's whole
     * budget went to one srflx-IPv6 plus one host-IPv6
     * (fixed fields ~75 B + 24 + 24 = ~123 B of 132 B;
     * nothing else fits), so the IPv4 tunnel host and the
     * IPv4 LAN host — the only pair that routes between a
     * phone tunneled into the home router and a peer on
     * the home Wi-Fi, the srflx pair needing NAT hairpin
     * at that router — were never signaled by either side.
     * IPv4 buckets go first because they are half the
     * bytes and carry the LAN/tunnel/NAT paths; one IPv6
     * srflx still rides along as the IPv6 representative
     * (its address/port are the host-IPv6 socket's, so it
     * reaches what host-IPv6 reaches). A v6-only phone is
     * unchanged: srflx-IPv6, then host-IPv6.
     *
     * [preferredHostAddress] (the VPN tunnel address, when
     * a tunnel is the default route) goes first overall,
     * ahead of priority: libwebrtc sorts the VPN interface
     * below the underlying network, so the one host
     * candidate the peer can actually route to ranked
     * last among hosts. This mirrors linked-device
     * dialing, which advertises the tunnel address and
     * dials it first (SYNC_PROTOCOL.md, "VPN / tunnel").
     * No match gathered is a no-op — selection then runs
     * exactly as without a preference.
     *
     * A candidate that does not fit the remaining budget
     * is skipped, not fatal — a smaller later one may
     * still fit. At least one candidate is always kept,
     * even if oversized credentials already blew the
     * budget: a three-fragment offer beats no offer.
     */
    private fun selectCandidates(
        gathered: List<Candidate>,
        ufrag: String,
        password: String,
        expanded: Boolean = false,
        preferredHostAddress: String? = null,
    ): List<Candidate> {
        if (gathered.isEmpty()) return emptyList()
        val preferred = gathered.firstOrNull { candidate ->
            preferredHostAddress != null &&
                candidate.type == CandidateType.HOST &&
                candidate.address == preferredHostAddress
        }
        val rest = gathered.filter { it != preferred }
        fun bucket(type: CandidateType, ipv6: Boolean) = ArrayDeque(
            rest.filter {
                it.type == type && (':' in it.address) == ipv6
            }.sortedByDescending { it.priority },
        )
        val interleaved = buildList {
            preferred?.let { add(it) }
            val queues = ArrayDeque(
                listOf(
                    bucket(CandidateType.SERVER_REFLEXIVE, ipv6 = false),
                    bucket(CandidateType.HOST, ipv6 = false),
                    bucket(CandidateType.SERVER_REFLEXIVE, ipv6 = true),
                    bucket(CandidateType.HOST, ipv6 = true),
                ),
            )
            while (queues.any { it.isNotEmpty() }) {
                val queue = queues.removeFirst()
                if (queue.isNotEmpty()) add(queue.removeFirst())
                queues.addLast(queue)
            }
        }
        // Fixed fields: magic/version/kind, session id,
        // length-prefixed ufrag/password, fingerprint,
        // setup, candidate count.
        var size = 3 + Long.SIZE_BYTES +
            1 + ufrag.toByteArray(Charsets.UTF_8).size +
            1 + password.toByteArray(Charsets.UTF_8).size +
            FINGERPRINT_BYTES + 1 + 1
        val maxCandidates = if (expanded) {
            MAX_CANDIDATES_EXPANDED
        } else {
            MAX_CANDIDATES_SENT
        }
        val byteBudget = if (expanded) {
            Int.MAX_VALUE
        } else {
            MAX_SIGNAL_PLAINTEXT_BYTES
        }
        val selected = mutableListOf<Candidate>()
        val iterator = interleaved.iterator()
        while (iterator.hasNext() && selected.size < maxCandidates) {
            val candidate = iterator.next()
            val candidateBytes = candidateEncodedBytes(candidate)
            val fits = selected.isEmpty() ||
                size + candidateBytes <= byteBudget
            if (fits) {
                selected += candidate
                size += candidateBytes
            }
        }
        return selected
    }

    /** Type, address-size, address, port, priority. */
    private fun candidateEncodedBytes(candidate: Candidate): Int =
        1 + 1 + (if (':' in candidate.address) 16 else 4) +
            Short.SIZE_BYTES + Int.SIZE_BYTES

    /** Rebuilds the deterministic data-channel-only SDP template. */
    fun toSdp(signal: Signal): String {
        val fingerprint = signal.fingerprint.joinToString(":") {
            "%02X".format(it.toInt() and 0xFF)
        }
        val candidates = signal.candidates.mapIndexed { index, candidate ->
            "a=candidate:${index + 1} 1 udp ${candidate.priority} " +
                "${candidate.address} ${candidate.port} typ ${candidate.type.sdpName} " +
                "generation 0 network-id ${index + 1} network-cost 10"
        }
        return buildList {
            add("v=0")
            add("o=- ${signal.sessionId and Long.MAX_VALUE} 2 IN IP4 127.0.0.1")
            add("s=-")
            add("t=0 0")
            add("a=group:BUNDLE 0")
            add("a=msid-semantic: WMS")
            add("m=application 9 UDP/DTLS/SCTP webrtc-datachannel")
            add("c=IN IP4 0.0.0.0")
            add("a=ice-ufrag:${signal.iceUfrag}")
            add("a=ice-pwd:${signal.icePassword}")
            add("a=ice-options:trickle")
            add("a=fingerprint:sha-256 $fingerprint")
            add("a=setup:${signal.setup}")
            add("a=mid:0")
            add("a=sctp-port:5000")
            add("a=max-message-size:262144")
            addAll(candidates)
        }.joinToString("\r\n", postfix = "\r\n")
    }

    fun encode(signal: Signal): ByteArray {
        require(signal.iceUfrag.length in 1..MAX_UFRAG_CHARS)
        require(signal.icePassword.length in 1..MAX_PASSWORD_CHARS)
        require(signal.fingerprint.size == FINGERPRINT_BYTES)
        require(signal.setup in SETUPS)
        require(signal.candidates.size in 1..MAX_CANDIDATES_RECEIVED)
        val out = ByteArrayOutputStream()
        out.write(MAGIC.toInt())
        out.write(VERSION.toInt())
        out.write(signal.kind.code.toInt())
        out.write(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(signal.sessionId).array())
        writeString(out, signal.iceUfrag)
        writeString(out, signal.icePassword)
        out.write(signal.fingerprint)
        out.write(
            when (signal.setup) {
                "actpass" -> 0
                "active" -> 1
                else -> 2
            },
        )
        out.write(signal.candidates.size)
        signal.candidates.forEach { candidate ->
            val address = InetAddress.getByName(candidate.address).address
            require(address.size == 4 || address.size == 16)
            require(candidate.port in 1..65535)
            out.write(candidate.type.code.toInt())
            out.write(address.size)
            out.write(address)
            out.write(ByteBuffer.allocate(Short.SIZE_BYTES).putShort(candidate.port.toShort()).array())
            out.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(candidate.priority.toInt()).array())
        }
        return out.toByteArray()
    }

    /** Strict decode; malformed or oversized input returns null. */
    fun decode(bytes: ByteArray): Signal? = runCatching {
        val input = Reader(bytes)
        require(input.byte() == MAGIC)
        require(input.byte() == VERSION)
        val kind = Kind.fromCode(input.byte()) ?: error("kind")
        val sessionId = input.long()
        val ufrag = input.string(MAX_UFRAG_CHARS)
        val password = input.string(MAX_PASSWORD_CHARS)
        val fingerprint = input.bytes(FINGERPRINT_BYTES)
        val setup = when (input.byte().toInt()) {
            0 -> "actpass"
            1 -> "active"
            2 -> "passive"
            else -> error("setup")
        }
        val count = input.byte().toInt() and 0xFF
        require(count in 1..MAX_CANDIDATES_RECEIVED)
        val candidates = List(count) {
            val type = CandidateType.fromCode(input.byte()) ?: error("candidate type")
            val addressSize = input.byte().toInt() and 0xFF
            require(addressSize == 4 || addressSize == 16)
            val address = InetAddress.getByAddress(input.bytes(addressSize)).hostAddress
                ?: error("address")
            val port = input.short().toInt() and 0xFFFF
            require(port in 1..65535)
            val priority = input.int().toLong() and 0xFFFF_FFFFL
            Candidate(type, address, port, priority)
        }
        require(input.exhausted())
        Signal(kind, sessionId, ufrag, password, fingerprint, setup, candidates)
    }.getOrNull()

    private fun parseFingerprint(text: String): ByteArray? {
        val parts = text.trim().split(Regex("\\s+"))
        if (parts.size != 2 || !parts[0].equals("sha-256", ignoreCase = true)) return null
        val hex = parts[1].split(':')
        if (hex.size != FINGERPRINT_BYTES) return null
        return runCatching {
            ByteArray(FINGERPRINT_BYTES) { index -> hex[index].toInt(16).toByte() }
        }.getOrNull()
    }

    // Guard-clause shape: one early return per malformed field.
    @Suppress("ReturnCount")
    private fun parseCandidate(text: String): Candidate? {
        val parts = text.trim().split(Regex("\\s+"))
        if (parts.size < 8) return null
        if (parts[1] != "1" || !parts[2].equals("udp", ignoreCase = true)) return null
        val priority = parts[3].toLongOrNull() ?: return null
        val address = parts[4]
        val port = parts[5].toIntOrNull() ?: return null
        if (parts[6] != "typ") return null
        val type = CandidateType.fromSdpName(parts[7]) ?: return null
        val parsedAddress = runCatching { InetAddress.getByName(address) }.getOrNull()
            ?: return null
        if (parsedAddress.address.size != 4 && parsedAddress.address.size != 16) return null
        if (port !in 1..65535) return null
        return Candidate(type, parsedAddress.hostAddress ?: address, port, priority)
    }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 255)
        out.write(bytes.size)
        out.write(bytes)
    }

    private class Reader(private val bytes: ByteArray) {
        private var offset = 0

        fun byte(): Byte {
            require(offset < bytes.size)
            return bytes[offset++]
        }

        fun bytes(count: Int): ByteArray {
            require(count >= 0 && offset + count <= bytes.size)
            return bytes.copyOfRange(offset, offset + count).also { offset += count }
        }

        fun short(): Short = ByteBuffer.wrap(bytes(Short.SIZE_BYTES)).short

        fun int(): Int = ByteBuffer.wrap(bytes(Int.SIZE_BYTES)).int

        fun long(): Long = ByteBuffer.wrap(bytes(Long.SIZE_BYTES)).long

        fun string(maxChars: Int): String {
            val size = byte().toInt() and 0xFF
            require(size in 1..maxChars)
            return bytes(size).toString(Charsets.UTF_8).also {
                require(it.length <= maxChars)
            }
        }

        fun exhausted(): Boolean = offset == bytes.size
    }
}
