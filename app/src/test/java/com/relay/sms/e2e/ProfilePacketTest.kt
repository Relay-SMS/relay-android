/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 74 — profile sync (wire format): the `0x0F` profile
 * packet round-trips the display name, the write time, and the
 * avatar hash, truncates an over-long name on a character
 * boundary, and never throws on garbage.
 */
class ProfilePacketTest {

    @Test
    fun `name time and hash round-trip`() {
        val decoded = ProfilePacket.decode(
            ProfilePacket.encode(
                displayName = "Kristin",
                updatedAtMs = 1_700_000_000_000L,
                avatarHashHex = "0123456789abcdef",
            ),
        )

        assertThat(decoded).isEqualTo(
            ProfilePacket.Decoded(
                displayName = "Kristin",
                updatedAtMs = 1_700_000_000_000L,
                avatarHashHex = "0123456789abcdef",
            ),
        )
    }

    @Test
    fun `a cleared name and no avatar round-trip as a deliberate clear`() {
        val decoded = ProfilePacket.decode(
            ProfilePacket.encode(displayName = null, updatedAtMs = 42L, avatarHashHex = null),
        )

        assertThat(decoded).isEqualTo(
            ProfilePacket.Decoded(
                displayName = null,
                updatedAtMs = 42L,
                avatarHashHex = null,
                deliberateClear = true,
            ),
        )
    }

    @Test
    fun `an unflagged empty packet is absence, never a deliberate clear`() {
        // Older builds minted now-stamped empty packets from a
        // lost/unreadable profile: same frame, no clear flag.
        val legacy = ProfilePacket.encode(
            displayName = null,
            updatedAtMs = 42L,
            avatarHashHex = null,
        )
        // Name-length byte sits at offset 22 (header 6 +
        // timestamp 8 + hash 8); clear its deliberate-clear flag.
        legacy[22] = 0
        val decoded = ProfilePacket.decode(legacy)

        assertThat(decoded?.displayName).isNull()
        assertThat(decoded?.avatarHashHex).isNull()
        assertThat(decoded?.deliberateClear).isFalse()
    }

    @Test
    fun `an empty profile at stamp zero carries no clear flag`() {
        val decoded = ProfilePacket.decode(
            ProfilePacket.encode(displayName = null, updatedAtMs = 0L, avatarHashHex = null),
        )

        assertThat(decoded?.deliberateClear).isFalse()
    }

    @Test
    fun `the packet fits one data-SMS segment`() {
        val bytes = ProfilePacket.encode(
            displayName = "A".repeat(200),
            updatedAtMs = 1L,
            avatarHashHex = "ffffffffffffffff",
        )

        assertThat(bytes.size).isAtMost(ProfilePacket.MAX_PACKET_BYTES)
        assertThat(bytes.size).isEqualTo(ProfilePacket.MAX_PACKET_BYTES)
    }

    @Test
    fun `a long name truncates on a character boundary, never mid-emoji`() {
        // 60 × "é" (2 bytes each) = 120 bytes > 109: the cut must
        // land after a whole character, and the result must still
        // decode as valid UTF-8.
        val name = "é".repeat(60)
        val truncated = ProfilePacket.truncateUtf8(name, ProfilePacket.MAX_NAME_BYTES)

        assertThat(truncated.toByteArray(Charsets.UTF_8).size)
            .isAtMost(ProfilePacket.MAX_NAME_BYTES)
        assertThat(truncated).isEqualTo("é".repeat(54))
        val decoded = ProfilePacket.decode(
            ProfilePacket.encode(displayName = name, updatedAtMs = 1L, avatarHashHex = null),
        )
        assertThat(decoded?.displayName).isEqualTo("é".repeat(54))
    }

    @Test
    fun `a bad avatar hash is a caller bug, not a packet`() {
        val error = runCatching {
            ProfilePacket.encode(displayName = "K", updatedAtMs = 1L, avatarHashHex = "xyz")
        }.exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `garbage never throws and never decodes`() {
        assertThat(ProfilePacket.decode(byteArrayOf())).isNull()
        assertThat(ProfilePacket.decode(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))).isNull()
        // A presence packet is not a profile packet.
        assertThat(ProfilePacket.decode(PresencePacket.encode(viewing = true))).isNull()
        // A truncated profile packet (header only, no name) is not one either.
        val full = ProfilePacket.encode(displayName = "K", updatedAtMs = 1L, avatarHashHex = null)
        assertThat(ProfilePacket.decode(full.copyOfRange(0, ProfilePacket.MIN_PACKET_BYTES - 1)))
            .isNull()
    }
}
