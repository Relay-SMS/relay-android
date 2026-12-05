/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Profile refresh request codec: round-trip, empty state, and rejection. */
class ProfileRequestPacketTest {

    @Test
    fun `round trips known profile and avatar file flag`() {
        val decoded = ProfileRequestPacket.decode(
            ProfileRequestPacket.encode(1_700_000_000_000L, "0123456789abcdef", true),
        )
        assertThat(decoded).isEqualTo(
            ProfileRequestPacket.Decoded(
                knownUpdatedAtMs = 1_700_000_000_000L,
                knownAvatarHashHex = "0123456789abcdef",
                hasAvatarFile = true,
            ),
        )
    }

    @Test
    fun `empty known state round trips as zero and null`() {
        val decoded = ProfileRequestPacket.decode(
            ProfileRequestPacket.encode(0L, null, false),
        )
        assertThat(decoded).isEqualTo(
            ProfileRequestPacket.Decoded(0L, null, false),
        )
    }

    @Test
    fun `encoded packet fits one data sms segment`() {
        val encoded = ProfileRequestPacket.encode(1L, "0123456789abcdef", true)
        assertThat(encoded.size).isEqualTo(ProfileRequestPacket.PROFILE_REQUEST_SIZE)
        assertThat(encoded.size).isAtMost(133)
    }

    @Test
    fun `rejects other packets and garbage`() {
        assertThat(ProfileRequestPacket.decode(ByteArray(0))).isNull()
        assertThat(
            ProfileRequestPacket.decode(
                ProfilePacket.encode("Kristin", 1L, null),
            ),
        ).isNull()
        val corrupted = ProfileRequestPacket.encode(1L, null, false)
        corrupted[5] = 0x10
        assertThat(ProfileRequestPacket.decode(corrupted)).isNull()
    }
}
