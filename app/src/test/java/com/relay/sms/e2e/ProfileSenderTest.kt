/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Profile self-heal: [ProfileSender.sendCurrentProfile] is the
 * establishment/rescue trigger — it sends only to an ENCRYPTED
 * peer and only when there is a name or avatar to send.
 */
class ProfileSenderTest {

    private class RecordingSender : E2eDataSmsSender {
        val sent = mutableListOf<ByteArray>()

        override fun sendDataMessage(
            address: String,
            subId: Int?,
            port: Int,
            data: ByteArray,
            kind: DataSmsKind,
        ): Boolean {
            sent += data
            return true
        }

        override fun sendTextMessage(
            address: String,
            subId: Int?,
            text: String,
            kind: DataSmsKind,
        ): Boolean = true
    }

    private fun senderWith(
        state: E2ePeerState,
        snapshot: OwnProfileRepository.Snapshot,
        recording: RecordingSender,
    ): ProfileSender {
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns state
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } returns snapshot
        return ProfileSender(recording, peers, own)
    }

    @Test
    fun `current profile sends to an encrypted peer`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot("Kristin", 123L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isTrue()
        assertThat(recording.sent).hasSize(1)
        assertThat(ProfilePacket.decode(recording.sent.single())?.displayName)
            .isEqualTo("Kristin")
    }

    @Test
    fun `current profile is not sent to a plain peer`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.UNKNOWN,
            OwnProfileRepository.Snapshot("Kristin", 123L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `empty profile sends nothing`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot(null, 0L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }
}
