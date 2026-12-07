/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ProfileAckPacketTest {

    @Test
    fun `ack round trips stamp and hash`() {
        val decoded = ProfileAckPacket.decode(
            ProfileAckPacket.encode(123456789L, "0123456789abcdef"),
        )
        assertThat(decoded?.updatedAtMs).isEqualTo(123456789L)
        assertThat(decoded?.avatarHashHex).isEqualTo("0123456789abcdef")
    }

    @Test
    fun `no-avatar ack round trips null hash`() {
        val decoded = ProfileAckPacket.decode(ProfileAckPacket.encode(42L, null))
        assertThat(decoded?.updatedAtMs).isEqualTo(42L)
        assertThat(decoded?.avatarHashHex).isNull()
    }

    @Test
    fun `other packets do not decode as ack`() {
        val profile = ProfilePacket.encode("Kristin", 42L, null)
        assertThat(ProfileAckPacket.decode(profile)).isNull()
        assertThat(ProfileAckPacket.decode(byteArrayOf(1, 2, 3))).isNull()
    }
}
