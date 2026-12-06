/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Avatar-propagation self-heal — the profile announce is
 * two-phase: the small profile packet reaches EVERY
 * encrypted peer before any avatar chunk burst starts, so
 * one peer's burst can never starve the announcement to
 * the rest (who would keep the old avatar).
 */
class ProfileSenderTwoPhaseTest {

    private class RecordingSender : E2eDataSmsSender {
        val sent = mutableListOf<Pair<String, DataSmsKind>>()

        override fun sendDataMessage(
            address: String,
            subId: Int?,
            port: Int,
            data: ByteArray,
            kind: DataSmsKind,
        ): Boolean {
            sent += address to kind
            return true
        }

        override fun sendTextMessage(
            address: String,
            subId: Int?,
            text: String,
            kind: DataSmsKind,
        ): Boolean = true
    }

    @Test fun `every peer gets the packet before any chunk burst`() = runTest {
        val recording = RecordingSender()
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.encryptedAddresses() } returns setOf("111", "222", "333")
        val sender = ProfileSender(recording, peers, mockk(relaxed = true))
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val snapshot = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = 456L,
            avatarHashHex = ProfileAvatarCodec.avatarHashHex(thumbnail),
            thumbnailBytes = thumbnail,
        )

        assertThat(sender.sendToAllEncrypted(null, snapshot)).isTrue()

        // Phase 1: three profile packets. Phase 2: per peer,
        // chunk(s) then the repeat packet.
        assertThat(recording.sent.take(3)).containsExactly(
            "111" to DataSmsKind.PROFILE,
            "222" to DataSmsKind.PROFILE,
            "333" to DataSmsKind.PROFILE,
        ).inOrder()
        val phase2 = recording.sent.drop(3)
        assertThat(phase2.filter { it.second == DataSmsKind.PROFILE_AVATAR })
            .hasSize(3)
        assertThat(phase2.filter { it.second == DataSmsKind.PROFILE })
            .containsExactly(
                "111" to DataSmsKind.PROFILE,
                "222" to DataSmsKind.PROFILE,
                "333" to DataSmsKind.PROFILE,
            ).inOrder()
    }
}
