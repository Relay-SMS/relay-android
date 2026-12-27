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
    private const val MAX_CANDIDATES = 6
    private const val MAX_UFRAG_CHARS = 32
    private const val MAX_PASSWORD_CHARS = 64
    private val SETUPS = setOf("actpass", "active", "passive")

    /** Extracts the compact signal from a gathered local SDP. */
    // Guard-clause shape: one early return per malformed field.
    @Suppress("ReturnCount")
    fun fromSdp(kind: Kind, sessionId: Long, sdp: String): Signal? {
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
        val candidates = lines
            .filter { it.startsWith("a=candidate:") }
            .mapNotNull { parseCandidate(it.removePrefix("a=candidate:")) }
            .distinctBy { Triple(it.type, it.address, it.port) }
            .sortedWith(
                compareBy<Candidate> {
                    if (it.type == CandidateType.SERVER_REFLEXIVE) 0 else 1
                }.thenByDescending { it.priority },
            )
            .take(MAX_CANDIDATES)
        if (candidates.isEmpty()) return null
        return Signal(kind, sessionId, ufrag, password, fingerprint, setup, candidates)
    }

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
        require(signal.candidates.size in 1..MAX_CANDIDATES)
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
        require(count in 1..MAX_CANDIDATES)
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
