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
 * Round 70 — boot status check (wire format): the `0x09`
 * request packet round-trips its flags, decodes nothing else,
 * and never throws on garbage.
 */
class BootStatusRequestPacketTest {

    @Test
    fun `both flags round-trip`() {
        val decoded = BootStatusRequestPacket.decode(
            BootStatusRequestPacket.encode(presenceRequested = true, readRequested = true),
        )

        assertThat(decoded).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = true),
        )
    }

    @Test
    fun `presence-only round-trips`() {
        val decoded = BootStatusRequestPacket.decode(
            BootStatusRequestPacket.encode(presenceRequested = true, readRequested = false),
        )

        assertThat(decoded).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = false),
        )
    }

    @Test
    fun `read-only round-trips`() {
        val decoded = BootStatusRequestPacket.decode(
            BootStatusRequestPacket.encode(presenceRequested = false, readRequested = true),
        )

        assertThat(decoded).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = false, readRequested = true),
        )
    }

    @Test
    fun `profile flag round-trips and defaults off`() {
        val decoded = BootStatusRequestPacket.decode(
            BootStatusRequestPacket.encode(
                presenceRequested = true,
                readRequested = false,
                profileRequested = true,
            ),
        )

        assertThat(decoded).isEqualTo(
            BootStatusRequestPacket.Decoded(
                presenceRequested = true,
                readRequested = false,
                profileRequested = true,
            ),
        )
        // A plain boot ping never asks for the profile.
        val boot = BootStatusRequestPacket.decode(
            BootStatusRequestPacket.encode(presenceRequested = true, readRequested = true),
        )
        assertThat(boot?.profileRequested).isFalse()
    }

    @Test
    fun `a request that asks for nothing is refused`() {
        val error = runCatching {
            BootStatusRequestPacket.encode(presenceRequested = false, readRequested = false)
        }.exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the packet is seven bytes with the 0x09 type`() {
        val bytes = BootStatusRequestPacket.encode(presenceRequested = true, readRequested = true)

        assertThat(bytes.size).isEqualTo(BootStatusRequestPacket.BOOT_STATUS_REQUEST_SIZE)
        assertThat(bytes[5]).isEqualTo(BootStatusRequestPacket.TYPE_BOOT_STATUS_REQUEST)
    }

    @Test
    fun `a presence packet is not a status request`() {
        assertThat(BootStatusRequestPacket.decode(PresencePacket.encode(viewing = true))).isNull()
    }

    @Test
    fun `a read receipt is not a status request`() {
        assertThat(BootStatusRequestPacket.decode(ReadReceiptPacket.encode(1L))).isNull()
    }

    @Test
    fun `garbage decodes to null and never throws`() {
        assertThat(BootStatusRequestPacket.decode(byteArrayOf())).isNull()
        assertThat(BootStatusRequestPacket.decode(ByteArray(7))).isNull()
        assertThat(BootStatusRequestPacket.decode(ByteArray(8))).isNull()
        assertThat(BootStatusRequestPacket.decode("RLYH".toByteArray())).isNull()
    }

    @Test
    fun `unknown flag bits are ignored`() {
        val bytes = BootStatusRequestPacket.encode(presenceRequested = true, readRequested = false)
        bytes[6] = (bytes[6].toInt() or 0x40).toByte()

        val decoded = BootStatusRequestPacket.decode(bytes)

        assertThat(decoded).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = false),
        )
    }
}
