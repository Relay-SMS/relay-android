/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.E2eHandshake.HandshakePacket
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Capability declaration packet tests (round 48 media, round 49
 * groups, design §2 / §13): the 0x03 packet, its exact 70-byte
 * size (the old-build swallow property), and old-build drop
 * behavior for unknown types.
 *
 * Byte layout (the type/flag constants are private to the codec,
 * so the tests use the documented offsets): [0..3] `RLYH` magic,
 * [4] version 1, [5] type 0x03, [6] flags (bit 0 = media capable,
 * bit 1 = group capable), [7] flags2, [8] flags3 (bit 0 = WebRTC
 * extras, bit 1 = direct text, bit 2 = direct media, bit 3 =
 * direct media stream v2; flags and flags2 are full).
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose body returns a value.
 */
class E2eHandshakeMediaCapabilityTest {

    private companion object {
        const val TYPE_OFFSET = 5
        const val FLAGS_OFFSET = 6
        const val FLAGS3_OFFSET = 8
        const val CAPABILITY_TYPE: Byte = 0x03
    }

    @Test
    fun `a capability packet encodes to exactly 70 bytes like a probe`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()

        assertThat(bytes.size).isEqualTo(70)
        assertThat(bytes.size).isEqualTo(E2eHandshake.PROBE_SIZE)
        assertThat(E2eHandshake.CAPABILITY_SIZE).isEqualTo(E2eHandshake.PROBE_SIZE)
    }

    @Test
    fun `a capability packet decodes back with all seven flags set`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()

        val decoded = E2eHandshake.decode(bytes)

        assertThat(decoded).isInstanceOf(HandshakePacket.Capability::class.java)
        assertThat((decoded as HandshakePacket.Capability).mediaCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).groupCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).groupMediaCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).chunkRecoveryCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).editDeleteCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).mediaDeleteCapable).isTrue()
        assertThat((decoded as HandshakePacket.Capability).avatarMmsCapable).isTrue()
    }

    @Test
    fun `a capability packet with the flags clear decodes as not capable`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()
        bytes[FLAGS_OFFSET] = 0x00

        val decoded = E2eHandshake.decode(bytes) as HandshakePacket.Capability

        assertThat(decoded.mediaCapable).isFalse()
        assertThat(decoded.groupCapable).isFalse()
        assertThat(decoded.groupMediaCapable).isFalse()
        assertThat(decoded.chunkRecoveryCapable).isFalse()
        assertThat(decoded.editDeleteCapable).isFalse()
        assertThat(decoded.mediaDeleteCapable).isFalse()
        assertThat(decoded.avatarMmsCapable).isFalse()
    }

    @Test
    fun `reserved flag bits are ignored on decode, bits 3 4 5 6 are chunk edit-delete media-delete avatar-mms`() {
        // Chunk recovery — bit 3 is meaningful; edit/delete —
        // bit 4; media delete — bit 5; avatar MMS — bit 6; bit 7 stays reserved and must
        // not break decoding when a newer build sets them. An
        // older build reads the bits it knows and ignores the
        // rest the same way, so it never claims a capability it
        // does not have.
        val reservedOnly = E2eHandshake.encodeCapabilityDeclaration()
        reservedOnly[FLAGS_OFFSET] = 0xC0.toByte() // bits 6-7, bits 0-5 clear
        val chunkOnly = E2eHandshake.encodeCapabilityDeclaration()
        chunkOnly[FLAGS_OFFSET] = 0xF8.toByte() // bits 3+4+5 + bits 6-7, bits 0-2 clear
        val allSet = E2eHandshake.encodeCapabilityDeclaration()
        allSet[FLAGS_OFFSET] = 0xFF.toByte() // all flags + every reserved bit

        val reserved = E2eHandshake.decode(reservedOnly) as HandshakePacket.Capability
        assertThat(reserved.mediaCapable).isFalse()
        assertThat(reserved.groupCapable).isFalse()
        assertThat(reserved.groupMediaCapable).isFalse()
        assertThat(reserved.chunkRecoveryCapable).isFalse()
        assertThat(reserved.editDeleteCapable).isFalse()
        assertThat(reserved.mediaDeleteCapable).isFalse()
        assertThat(reserved.avatarMmsCapable).isTrue()
        val chunk = E2eHandshake.decode(chunkOnly) as HandshakePacket.Capability
        assertThat(chunk.mediaCapable).isFalse()
        assertThat(chunk.groupCapable).isFalse()
        assertThat(chunk.groupMediaCapable).isFalse()
        assertThat(chunk.chunkRecoveryCapable).isTrue()
        assertThat(chunk.editDeleteCapable).isTrue()
        assertThat(chunk.mediaDeleteCapable).isTrue()
        assertThat(chunk.avatarMmsCapable).isTrue()
        val all = E2eHandshake.decode(allSet) as HandshakePacket.Capability
        assertThat(all.mediaCapable).isTrue()
        assertThat(all.groupCapable).isTrue()
        assertThat(all.groupMediaCapable).isTrue()
        assertThat(all.chunkRecoveryCapable).isTrue()
        assertThat(all.editDeleteCapable).isTrue()
        assertThat(all.mediaDeleteCapable).isTrue()
        assertThat(all.avatarMmsCapable).isTrue()
    }

    @Test
    fun `the RLYH text form passes the old-build gate`() {
        // The old-build gate (E2eHandshakeSmsGate) swallows a
        // `RLYH:` text only when it decodes to 70 or 102 bytes — a
        // 70-byte capability packet is therefore invisible on an
        // old build (it decodes the type, finds 0x03 unknown, and
        // drops it), instead of surfacing as a visible bubble.
        val text = E2eHandshakeSms.encode(E2eHandshake.encodeCapabilityDeclaration())

        assertThat(E2eHandshakeSms.isHandshakeSms(text)).isTrue()
        assertThat(E2eHandshakeSms.parse(text)).isNotNull()
    }

    @Test
    fun `a short capability packet would NOT pass the old-build gate`() {
        // The counterfactual that fixes the packet at 70 bytes: a
        // 6-byte 0x03 packet is a valid-looking `RLYH:` text to a
        // human, but the old build's length check rejects it and
        // the gibberish would surface as a visible bubble.
        // Built by hand: `encode` itself refuses anything but a
        // 70- or 102-byte packet, so the short text can only be
        // assembled directly.
        val short = ByteArray(6)
        short[0] = 'R'.code.toByte()
        short[1] = 'L'.code.toByte()
        short[2] = 'Y'.code.toByte()
        short[3] = 'H'.code.toByte()
        short[4] = 0x01
        short[5] = CAPABILITY_TYPE

        val text = E2eHandshakeSms.MAGIC + Base64.getEncoder().encodeToString(short)

        assertThat(E2eHandshakeSms.isHandshakeSms(text)).isFalse()
    }

    @Test
    fun `decode drops an unknown packet type silently`() {
        // Old-build behavior for a type this build does not know:
        // null, no exception — the packet is dropped, never a
        // placeholder, never a crash.
        val bytes = E2eHandshake.encodeCapabilityDeclaration()
        bytes[TYPE_OFFSET] = 0x04

        assertThat(E2eHandshake.decode(bytes)).isNull()
    }

    @Test
    fun `decode drops a wrong-size capability packet`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()
        val truncated = bytes.copyOf(69)
        val extended = bytes + 0x00.toByte()

        assertThat(E2eHandshake.decode(truncated)).isNull()
        assertThat(E2eHandshake.decode(extended)).isNull()
    }

    @Test
    fun `the capability type is 0x03 and distinct from probe and bundle`() {
        val curveKey = ByteArray(32) { it.toByte() }
        val edKey = ByteArray(32) { (it + 32).toByte() }
        val oneTimeKey = ByteArray(32) { (it + 64).toByte() }

        assertThat(E2eHandshake.encodeCapabilityDeclaration()[TYPE_OFFSET]).isEqualTo(CAPABILITY_TYPE)
        assertThat(E2eHandshake.encodeProbe(curveKey, edKey)[TYPE_OFFSET]).isEqualTo(0x01.toByte())
        assertThat(E2eHandshake.encodeBundle(curveKey, edKey, oneTimeKey)[TYPE_OFFSET]).isEqualTo(0x02.toByte())
    }

    @Test
    fun `the capability packet carries the RLYH magic and version 1`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()

        assertThat(bytes.sliceArray(0..3).toString(Charsets.UTF_8)).isEqualTo("RLYH")
        assertThat(bytes[4]).isEqualTo(0x01.toByte())
        assertThat(bytes[TYPE_OFFSET]).isEqualTo(CAPABILITY_TYPE)
    }

    @Test
    fun `a capability packet declares WebRTC extras in flags3 bit 0`() {
        val bytes = E2eHandshake.encodeCapabilityDeclaration()

        // Flags3 is the third payload byte: flags [6] and
        // flags2 [7] are full, so the bit lives at offset + 2.
        // Bit 1 (direct text), bit 2 (direct media) and bit 3
        // (direct media stream v2) ride the same byte.
        assertThat(bytes[FLAGS3_OFFSET]).isEqualTo(0x0F.toByte())
        val decoded = E2eHandshake.decode(bytes) as HandshakePacket.Capability
        assertThat(decoded.webrtcExtrasCapable).isTrue()
        assertThat(decoded.directTextCapable).isTrue()
        assertThat(decoded.directMediaCapable).isTrue()
        assertThat(decoded.directMediaStreamV2Capable).isTrue()
        // Still probe-sized: an old build reads flags/flags2,
        // ignores this padding byte, and never claims it.
        assertThat(bytes.size).isEqualTo(70)
    }

    @Test
    fun `a pre-flags3 declaration decodes as not WebRTC extras capable`() {
        // An older build leaves the flags3 byte zero (padding).
        val bytes = E2eHandshake.encodeCapabilityDeclaration()
        bytes[FLAGS3_OFFSET] = 0x00

        val decoded = E2eHandshake.decode(bytes) as HandshakePacket.Capability

        assertThat(decoded.webrtcExtrasCapable).isFalse()
        assertThat(decoded.directTextCapable).isFalse()
        assertThat(decoded.directMediaCapable).isFalse()
        assertThat(decoded.directMediaStreamV2Capable).isFalse()
        // The rest of the declaration still decodes.
        assertThat(decoded.mediaCapable).isTrue()
        assertThat(decoded.disappearingCapable).isTrue()
    }

    @Test
    fun `flags3 reserved bits are ignored on decode`() {
        val reservedOnly = E2eHandshake.encodeCapabilityDeclaration()
        reservedOnly[FLAGS3_OFFSET] = 0xF0.toByte() // bits 4-7, bits 0-3 clear
        val allSet = E2eHandshake.encodeCapabilityDeclaration()
        allSet[FLAGS3_OFFSET] = 0xFF.toByte() // bits 0-3 + every reserved bit

        val reserved = E2eHandshake.decode(reservedOnly) as HandshakePacket.Capability
        assertThat(reserved.webrtcExtrasCapable).isFalse()
        assertThat(reserved.directTextCapable).isFalse()
        assertThat(reserved.directMediaCapable).isFalse()
        assertThat(reserved.directMediaStreamV2Capable).isFalse()
        val all = E2eHandshake.decode(allSet) as HandshakePacket.Capability
        assertThat(all.webrtcExtrasCapable).isTrue()
        assertThat(all.directTextCapable).isTrue()
        assertThat(all.directMediaCapable).isTrue()
        assertThat(all.directMediaStreamV2Capable).isTrue()
    }
}
