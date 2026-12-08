/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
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

    @Test fun `chunk bursts go only to peers talked to in the last 30 days`() = runTest {
        val recording = RecordingSender()
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.encryptedAddresses() } returns setOf("111", "222")
        val now = System.currentTimeMillis()
        fun conversation(address: String, lastMessageAt: Long) = ConversationEntity(
            threadId = null,
            addressesCsv = address,
            displayName = null,
            lastMessageAt = lastMessageAt,
            lastMessagePreview = null,
        )
        val dao = mockk<ConversationDao>()
        coEvery { dao.snapshotOneToOneConversations() } returns listOf(
            conversation("111", now),
            conversation("222", now - ProfileSender.RECENT_PEER_WINDOW_MS - 1),
        )
        coEvery { dao.snapshotGroupConversations() } returns emptyList()
        val sender = ProfileSender(recording, peers, mockk(relaxed = true), dao)
        sender.chunkPacingMs = 0
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val snapshot = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = 456L,
            avatarHashHex = ProfileAvatarCodec.avatarHashHex(thumbnail),
            thumbnailBytes = thumbnail,
        )

        assertThat(sender.sendToAllEncrypted(null, snapshot)).isTrue()

        // Only the recent peer is pinged at all (packet or
        // chunks); the stale peer re-pulls on next thread open.
        // The packet goes twice by design: announce, then the
        // repeat after the chunk burst.
        assertThat(
            recording.sent.filter { it.second == DataSmsKind.PROFILE }
                .map { it.first },
        ).containsExactly("111", "111")
        assertThat(
            recording.sent.filter { it.second == DataSmsKind.PROFILE_AVATAR }
                .map { it.first },
        ).containsExactly("111")
    }
}
