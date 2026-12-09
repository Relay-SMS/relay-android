/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.LastViewedStore
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Avatar-propagation self-heal — the profile-request answer
 * breaks the last-writer-wins deadlock: when the requester
 * holds a record stamped at/after ours with different
 * content, our profile is re-stamped past theirs (persisted)
 * and sent in full, instead of resending a stamp their merge
 * rejects forever while the old avatar keeps showing.
 */
class BootStatusResponderProfileRequestTest {

    private class FakeSettings : AppSettingsSource {
        private val value = AppSettings()
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    @Test fun `restampTarget covers the deadlock shapes and the future cap`() {
        val now = 10_000L
        // Known after ours: restamp past it (or to now).
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = 6_000L, "a", "a"),
        ).isEqualTo(now)
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = 12_000L, "a", "b"),
        ).isEqualTo(12_001L)
        // Equal stamp, different hash: the tie-break deadlock.
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = 5_000L, "a", "b"),
        ).isEqualTo(now)
        // Equal stamp, same hash: unchanged, no restamp.
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = 5_000L, "a", "a"),
        ).isNull()
        // Known older than ours: our resend already wins.
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = 4_000L, "a", "b"),
        ).isNull()
        // Absurd future known stamp: ignored for restamping.
        val absurd = now + BootStatusResponder.MAX_RESTAMP_FUTURE_MS + 1
        assertThat(
            BootStatusResponder.restampTarget(now, oursMs = 5_000L, knownMs = absurd, "a", "b"),
        ).isNull()
    }

    @Test fun `a deadlocked request restamps, persists and sends in full`() = runTest {
        val now = System.currentTimeMillis()
        val ours = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = now - 60_000L,
            avatarHashHex = "aaaaaaaaaaaaaaaa",
            thumbnailBytes = byteArrayOf(1, 2, 3),
        )
        val knownMs = now - 30_000L
        val repository = mockk<OwnProfileRepository>()
        coEvery { repository.snapshot() } returns ours
        val restampTarget = slot<Long>()
        coEvery { repository.restamp(ours, capture(restampTarget)) } answers {
            ours.copy(updatedAtMs = restampTarget.captured)
        }
        val sender = mockk<ProfileSender>()
        val sentSnapshot = slot<OwnProfileRepository.Snapshot>()
        val sentChunks = slot<Boolean>()
        every {
            sender.sendProfileAsync(any(), any(), capture(sentSnapshot), capture(sentChunks), any())
        } returns Unit
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED

        val responder = BootStatusResponder(
            presenceSender = mockk(relaxed = true),
            readReceiptSender = mockk(relaxed = true),
            conversationRepo = mockk<ConversationRepository>(relaxed = true),
            peers = peers,
            messageDao = mockk<MessageDao>(relaxed = true),
            settings = FakeSettings(),
            groupSessions = mockk(relaxed = true),
            groupStateProvider = mockk(relaxed = true),
            lastViewedStore = mockk<LastViewedStore>(relaxed = true),
            lastViewedSender = mockk(relaxed = true),
            profileSender = sender,
            ownProfileRepository = repository,
        )

        val answered = responder.onProfileRequest(
            address = "5551234567",
            request = ProfileRequestPacket.Decoded(
                knownUpdatedAtMs = knownMs,
                knownAvatarHashHex = "bbbbbbbbbbbbbbbb",
                hasAvatarFile = true,
            ),
        )

        assertThat(answered).isTrue()
        // Restamped past the requester's record and persisted
        // through the repository, then sent WITH chunks even
        // though the requester held a (stale) thumbnail file.
        assertThat(restampTarget.captured).isGreaterThan(knownMs)
        assertThat(sentSnapshot.captured.updatedAtMs).isEqualTo(restampTarget.captured)
        assertThat(sentChunks.captured).isTrue()
    }

    /** A responder whose profile sender/repository are recording mocks. */
    private fun responderWithProfile(
        sender: ProfileSender,
        repository: OwnProfileRepository,
    ): BootStatusResponder {
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED
        val conversationRepo = mockk<ConversationRepository>()
        coEvery { conversationRepo.findOneToOneConversationId(any()) } returns 11L
        return BootStatusResponder(
            presenceSender = mockk(relaxed = true),
            readReceiptSender = mockk(relaxed = true),
            conversationRepo = conversationRepo,
            peers = peers,
            messageDao = mockk<MessageDao>(relaxed = true),
            settings = FakeSettings(),
            groupSessions = mockk(relaxed = true),
            groupStateProvider = mockk(relaxed = true),
            lastViewedStore = mockk<LastViewedStore>(relaxed = true),
            lastViewedSender = mockk(relaxed = true),
            profileSender = sender,
            ownProfileRepository = repository,
        )
    }

    @Test fun `a matching profile request earns silence`() = runTest {
        val ours = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = 5_000L,
            avatarHashHex = "aaaaaaaaaaaaaaaa",
            thumbnailBytes = byteArrayOf(1, 2, 3),
        )
        val repository = mockk<OwnProfileRepository>()
        coEvery { repository.snapshot() } returns ours
        val sender = mockk<ProfileSender>(relaxed = true)

        val answered = responderWithProfile(sender, repository).onProfileRequest(
            address = "5551234567",
            request = ProfileRequestPacket.Decoded(
                knownUpdatedAtMs = 5_000L,
                knownAvatarHashHex = "aaaaaaaaaaaaaaaa",
                hasAvatarFile = true,
            ),
        )

        assertThat(answered).isFalse()
        verify(exactly = 0) { sender.sendProfileAsync(any(), any(), any(), any(), any()) }
    }

    @Test fun `a plain boot answer sends no profile, a flagged ask does`() = runTest {
        val ours = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = 5_000L,
            avatarHashHex = "aaaaaaaaaaaaaaaa",
            thumbnailBytes = byteArrayOf(1, 2, 3),
        )
        val repository = mockk<OwnProfileRepository>()
        coEvery { repository.snapshot() } returns ours
        val sender = mockk<ProfileSender>(relaxed = true)
        val responder = responderWithProfile(sender, repository)

        responder.onStatusRequest(
            address = "5551234567",
            request = BootStatusRequestPacket.Decoded(
                presenceRequested = true,
                readRequested = true,
            ),
        )
        verify(exactly = 0) { sender.sendProfileAsync(any(), any(), any(), any(), any()) }

        responder.onStatusRequest(
            address = "5551234567",
            request = BootStatusRequestPacket.Decoded(
                presenceRequested = true,
                readRequested = false,
                profileRequested = true,
            ),
        )
        verify(exactly = 1) {
            sender.sendProfileAsync("5551234567", any(), ours, false, false)
        }
    }
}
