/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.E2eHandshake.HandshakePacket
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * Handshake codec tests (design §2.2): probe/bundle packets, their
 * exact sizes (70 / 102 bytes, one data-SMS segment each), and
 * invalid-input rejection. Pure JVM — no telephony, no Android APIs.
 */
class E2eHandshakeTest {

    private val curveKey: ByteArray = ByteArray(32) { it.toByte() }
    private val edKey: ByteArray = ByteArray(32) { (it + 32).toByte() }
    private val oneTimeKey: ByteArray = ByteArray(32) { (it + 64).toByte() }

    @Test
    fun `the handshake port is 47832`() {
        assertThat(E2eHandshake.E2E_DATA_SMS_PORT).isEqualTo(47832)
    }

    @Test
    fun `a probe encodes to 70 bytes and decodes back`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        assertThat(bytes.size).isEqualTo(70)
        assertThat(E2eHandshake.PROBE_SIZE).isEqualTo(70)
        val decoded = E2eHandshake.decode(bytes)
        assertThat(decoded).isInstanceOf(HandshakePacket.Probe::class.java)
        val probe = decoded as HandshakePacket.Probe
        assertThat(probe.curveKey).isEqualTo(curveKey)
        assertThat(probe.edKey).isEqualTo(edKey)
    }

    // ──────────────────── Round 47: the manual flag ────────────────────
    // Bit 7 (0x80) of the type byte marks a probe the user sent by
    // tapping Retry: the receiver bypasses its bundle rate limit for
    // it. Same 70-byte packet, same format — one bit, both channels.

    @Test
    fun `a manual probe encodes to 70 bytes with the flag bit set and decodes back as manual`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey, manual = true)

        assertThat(bytes.size).isEqualTo(70)
        // The flag is bit 7 of the type byte: 0x01 (probe) | 0x80.
        // (Masked to unsigned: the byte itself reads as -127.)
        assertThat(bytes[5].toInt() and 0xFF).isEqualTo(0x81)
        val decoded = E2eHandshake.decode(bytes)
        assertThat(decoded).isInstanceOf(HandshakePacket.Probe::class.java)
        val probe = decoded as HandshakePacket.Probe
        assertThat(probe.manual).isTrue()
        assertThat(probe.curveKey).isEqualTo(curveKey)
        assertThat(probe.edKey).isEqualTo(edKey)
    }

    @Test
    fun `an automatic probe decodes as not manual`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)

        assertThat(bytes[5]).isEqualTo(0x01)
        val probe = E2eHandshake.decode(bytes) as HandshakePacket.Probe
        assertThat(probe.manual).isFalse()
    }

    @Test
    fun `a manual probe and an automatic probe with the same keys are not equal`() {
        val manual = E2eHandshake.decode(E2eHandshake.encodeProbe(curveKey, edKey, manual = true))
        val automatic = E2eHandshake.decode(E2eHandshake.encodeProbe(curveKey, edKey))

        assertThat(manual).isNotEqualTo(automatic)
    }

    @Test
    fun `decode rejects an unknown type even with the flag bit set`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[5] = 0x84.toByte()

        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `decode ignores the flag bit on a bundle`() {
        val bytes = E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey)
        bytes[5] = 0x82.toByte()

        val decoded = E2eHandshake.decode(bytes)
        assertThat(decoded).isInstanceOf(HandshakePacket.Bundle::class.java)
        val bundle = decoded as HandshakePacket.Bundle
        assertThat(bundle.oneTimeKey).isEqualTo(oneTimeKey)
    }

    @Test
    fun `a bundle encodes to 102 bytes and decodes back`() {
        val bytes = E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey)
        assertThat(bytes.size).isEqualTo(102)
        assertThat(E2eHandshake.BUNDLE_SIZE).isEqualTo(102)
        val decoded = E2eHandshake.decode(bytes)
        assertThat(decoded).isInstanceOf(HandshakePacket.Bundle::class.java)
        val bundle = decoded as HandshakePacket.Bundle
        assertThat(bundle.curveKey).isEqualTo(curveKey)
        assertThat(bundle.edKey).isEqualTo(edKey)
        assertThat(bundle.oneTimeKey).isEqualTo(oneTimeKey)
    }

    @Test
    fun `probe and bundle share the RLYH magic and version`() {
        val probe = E2eHandshake.encodeProbe(curveKey, edKey)
        val bundle = E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey)
        assertThat(probe.copyOfRange(0, 4).toString(Charsets.UTF_8)).isEqualTo("RLYH")
        assertThat(bundle.copyOfRange(0, 4).toString(Charsets.UTF_8)).isEqualTo("RLYH")
        assertThat(probe[4]).isEqualTo(0x01)
        assertThat(bundle[4]).isEqualTo(0x01)
        assertThat(probe[5]).isEqualTo(0x01)
        assertThat(bundle[5]).isEqualTo(0x02)
    }

    @Test
    fun `decode rejects bad magic`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[0] = 'X'.code.toByte()
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `decode rejects a bad version`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[4] = 0x02
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `decode rejects an unknown type`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[5] = 0x06 // 0x04 is the typing type since round 62, 0x05 is group typing since round 65
        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `decode rejects wrong lengths`() {
        val probe = E2eHandshake.encodeProbe(curveKey, edKey)
        assertThat(E2eHandshake.decode(probe.copyOfRange(0, 69))).isNull()
        assertThat(E2eHandshake.decode(probe + byteArrayOf(0x00))).isNull()
        val bundle = E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey)
        assertThat(E2eHandshake.decode(bundle.copyOfRange(0, 101))).isNull()
        assertThat(E2eHandshake.decode(bundle + byteArrayOf(0x00))).isNull()
        // A probe-length packet with the bundle type is neither packet.
        val mistyped = E2eHandshake.encodeProbe(curveKey, edKey)
        mistyped[5] = 0x02
        assertThat(E2eHandshake.decode(mistyped)).isNull()
    }

    @Test
    fun `decode rejects empty and truncated input`() {
        assertThat(E2eHandshake.decode(byteArrayOf())).isNull()
        assertThat(E2eHandshake.decode(byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01))).isNull()
        assertThat(E2eHandshake.decode("hello".toByteArray())).isNull()
    }

    // ──────────────────── decodeWithReason ────────────────────
    // The reason-carrying decode: same verdicts as decode(), plus
    // the failure kind, so the handler can log WHY a packet was
    // dropped instead of dropping it silently.

    @Test
    fun `decodeWithReason returns the packet for a valid probe and bundle`() {
        val probe = E2eHandshake.decodeWithReason(E2eHandshake.encodeProbe(curveKey, edKey))
        assertThat(probe).isInstanceOf(E2eHandshake.DecodeResult.Packet::class.java)
        val decodedProbe = (probe as E2eHandshake.DecodeResult.Packet).packet
        assertThat(decodedProbe).isInstanceOf(HandshakePacket.Probe::class.java)
        val bundle = E2eHandshake.decodeWithReason(
            E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey),
        )
        assertThat(bundle).isInstanceOf(E2eHandshake.DecodeResult.Packet::class.java)
        assertThat((bundle as E2eHandshake.DecodeResult.Packet).packet)
            .isInstanceOf(HandshakePacket.Bundle::class.java)
    }

    @Test
    fun `decodeWithReason names too-short input`() {
        assertThat(E2eHandshake.decodeWithReason(byteArrayOf()))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.TOO_SHORT,
                ),
            )
        assertThat(E2eHandshake.decodeWithReason(byteArrayOf(0x52, 0x4C, 0x59, 0x48, 0x01)))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.TOO_SHORT,
                ),
            )
    }

    @Test
    fun `decodeWithReason names bad magic`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[0] = 'X'.code.toByte()

        assertThat(E2eHandshake.decodeWithReason(bytes))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.BAD_MAGIC,
                ),
            )
    }

    @Test
    fun `decodeWithReason names a bad version`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[4] = 0x02

        assertThat(E2eHandshake.decodeWithReason(bytes))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.BAD_VERSION,
                ),
            )
    }

    @Test
    fun `decodeWithReason names an unknown type`() {
        val bytes = E2eHandshake.encodeProbe(curveKey, edKey)
        bytes[5] = 0x06 // 0x04 is the typing type since round 62, 0x05 is group typing since round 65

        assertThat(E2eHandshake.decodeWithReason(bytes))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.UNKNOWN_TYPE,
                ),
            )
    }

    @Test
    fun `decodeWithReason names a wrong length for a known type`() {
        val shortProbe = E2eHandshake.encodeProbe(curveKey, edKey).copyOfRange(0, 69)
        assertThat(E2eHandshake.decodeWithReason(shortProbe))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
        // A probe-length packet with the bundle type is neither packet.
        val mistyped = E2eHandshake.encodeProbe(curveKey, edKey)
        mistyped[5] = 0x02
        assertThat(E2eHandshake.decodeWithReason(mistyped))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
    }

    @Test
    fun `encode rejects keys that are not 32 bytes`() {
        val short = ByteArray(31)
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeProbe(short, edKey)
        }
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeProbe(curveKey, short)
        }
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeBundle(curveKey, edKey, short)
        }
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeBundle(curveKey, edKey, ByteArray(33))
        }
    }

    // ──────────────────── typing (round 62) ────────────────────

    @Test
    fun `a typing START encodes to 7 bytes and decodes back as typing`() {
        val bytes = E2eHandshake.encodeTyping(typing = true)
        assertThat(bytes.size).isEqualTo(E2eHandshake.TYPING_SIZE)
        assertThat(bytes.size).isEqualTo(7)
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.Typing(typing = true))
    }

    @Test
    fun `a typing STOP encodes to 7 bytes and decodes back as stopped`() {
        val bytes = E2eHandshake.encodeTyping(typing = false)
        assertThat(bytes.size).isEqualTo(7)
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.Typing(typing = false))
    }

    @Test
    fun `decodeWithReason accepts a typing packet`() {
        val result = E2eHandshake.decodeWithReason(E2eHandshake.encodeTyping(typing = true))
        assertThat(result)
            .isEqualTo(E2eHandshake.DecodeResult.Packet(HandshakePacket.Typing(typing = true)))
    }

    @Test
    fun `decode rejects a typing packet of the wrong length`() {
        val short = E2eHandshake.encodeTyping(typing = true).copyOfRange(0, 6)
        assertThat(E2eHandshake.decodeWithReason(short))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
        // A probe-length packet carrying the typing type is neither packet.
        val mistyped = E2eHandshake.encodeProbe(curveKey, edKey)
        mistyped[5] = 0x04
        assertThat(E2eHandshake.decodeWithReason(mistyped))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
    }

    @Test
    fun `decode treats any non-01 typing byte as stopped`() {
        val bytes = E2eHandshake.encodeTyping(typing = true)
        // A stray / future state byte must never read as "typing":
        // only 0x01 means typing, everything else is STOP.
        bytes[6] = 0x02
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.Typing(typing = false))
    }

    @Test
    fun `a typing packet shares the RLYH magic and version`() {
        val bytes = E2eHandshake.encodeTyping(typing = true)
        assertThat(bytes.copyOfRange(0, 4)).isEqualTo(byteArrayOf(0x52, 0x4C, 0x59, 0x48))
        assertThat(bytes[4]).isEqualTo(0x01)
        assertThat(bytes[5]).isEqualTo(0x04)
    }

    // ──────────────────── group typing (round 65) ────────────────────

    @Test
    fun `a group typing START encodes to 23 bytes and decodes back with its group id`() {
        val bytes = E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = true)
        assertThat(bytes.size).isEqualTo(E2eHandshake.GROUP_TYPING_SIZE)
        assertThat(bytes.size).isEqualTo(23)
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.GroupTyping(groupIdHex = GROUP_ID_HEX, typing = true))
    }

    @Test
    fun `a group typing STOP encodes to 23 bytes and decodes back as stopped`() {
        val bytes = E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = false)
        assertThat(bytes.size).isEqualTo(23)
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.GroupTyping(groupIdHex = GROUP_ID_HEX, typing = false))
    }

    @Test
    fun `decodeWithReason accepts a group typing packet`() {
        val result = E2eHandshake.decodeWithReason(
            E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = true),
        )
        assertThat(result)
            .isEqualTo(
                E2eHandshake.DecodeResult.Packet(
                    HandshakePacket.GroupTyping(groupIdHex = GROUP_ID_HEX, typing = true),
                ),
            )
    }

    @Test
    fun `decode rejects a group typing packet of the wrong length`() {
        val short = E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = true)
            .copyOfRange(0, 22)
        assertThat(E2eHandshake.decodeWithReason(short))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
        // A probe-length packet carrying the group typing type is neither packet.
        val mistyped = E2eHandshake.encodeProbe(curveKey, edKey)
        mistyped[5] = 0x05
        assertThat(E2eHandshake.decodeWithReason(mistyped))
            .isEqualTo(
                E2eHandshake.DecodeResult.Failure(
                    E2eHandshake.DecodeFailureReason.WRONG_LENGTH,
                ),
            )
    }

    @Test
    fun `decode treats any non-01 group typing byte as stopped`() {
        val bytes = E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = true)
        // A stray / future state byte must never read as "typing":
        // only 0x01 means typing, everything else is STOP.
        bytes[22] = 0x02
        assertThat(E2eHandshake.decode(bytes))
            .isEqualTo(HandshakePacket.GroupTyping(groupIdHex = GROUP_ID_HEX, typing = false))
    }

    @Test
    fun `a group typing packet shares the RLYH magic and version and carries type 0x05`() {
        val bytes = E2eHandshake.encodeGroupTyping(GROUP_ID_HEX, typing = true)
        assertThat(bytes.copyOfRange(0, 4)).isEqualTo(byteArrayOf(0x52, 0x4C, 0x59, 0x48))
        assertThat(bytes[4]).isEqualTo(0x01)
        assertThat(bytes[5]).isEqualTo(0x05)
    }

    @Test
    fun `encodeGroupTyping rejects a malformed group id`() {
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeGroupTyping("not-hex", typing = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            E2eHandshake.encodeGroupTyping("0123", typing = true)
        }
    }

    companion object {
        /** A fixed valid group id (16 bytes, 32 lowercase hex chars). */
        private const val GROUP_ID_HEX = "0123456789abcdef0123456789abcdef"
    }
}
