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
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 70 — boot status check (send side): one `0x09` request
 * goes out per encrypted 1:1 peer on boot, with the flags from
 * this phone's toggles — and never twice in one boot, never to
 * a peer without a session or without a 1:1 thread, and never
 * when both toggles are off. A peer whose radio refuses the send
 * is a silent no-op, not an error.
 *
 * Round 71 — groups: one `0x0A` request goes out per member of
 * each fully encrypted group, under the same once-per-boot flag
 * and the same toggles — and never to a group that is still
 * setting up, or whose member list cannot be resolved.
 */
class BootStatusRequesterTest {

    private class FakeSettings(
        presenceIndicators: Boolean,
        readReceipts: Boolean,
    ) : AppSettingsSource {
        private val value = AppSettings(
            encryption = EncryptionSettings(
                presenceIndicators = presenceIndicators,
                readReceipts = readReceipts,
            ),
        )
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings? = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private companion object {
        const val BOB = "1111111111"
        const val CAROL = "2222222222"
        const val DAVE = "3333333333"
        const val EVE = "4444444444"
        const val FRANK = "5555555555"
        const val OWN = "9999999999"
        const val CONV_BOB = 11L
        const val CONV_CAROL = 12L
    }

    private class Harness(
        presenceIndicators: Boolean = true,
        readReceipts: Boolean = true,
    ) {
        val peerDao = FakeE2ePeerDao()
        val sender = RecordingDataSmsSender()
        val repo = mockk<ConversationRepository>()
        val conversationDao = mockk<ConversationDao>()
        val groupSessions = mockk<E2eGroupSessionManager>()
        val peers = E2ePeerRepository(peerDao)

        // Round 73 — the presence manager the requester notes
        // its requests in. A standalone scope: the note path
        // never launches anything (no hydration without a store,
        // no expiry without a receipt), so the test scope is
        // not needed here.
        val presenceManager = PresenceManager(
            CoroutineScope(Dispatchers.Unconfined),
            null,
            null,
        )

        val requester = BootStatusRequester(
            peers = peers,
            conversationRepo = repo,
            dataSmsSender = sender,
            settings = FakeSettings(presenceIndicators, readReceipts),
            conversationDao = conversationDao,
            groupSessions = groupSessions,
            groupStateProvider = E2eGroupStateProvider(peers, FakeBlockedRepo()),
            presenceManager = presenceManager,
        )

        init {
            coEvery { repo.findOneToOneConversationId(BOB) } returns CONV_BOB
            coEvery { repo.findOneToOneConversationId(CAROL) } returns CONV_CAROL
            coEvery { repo.findOneToOneConversationId(DAVE) } returns null
            coEvery { conversationDao.snapshotGroupConversations() } returns emptyList()
            coEvery { groupSessions.resolveMemberList(any()) } returns null
        }

        suspend fun addPeer(
            address: String,
            state: E2ePeerState,
            groupCapable: Boolean = false,
        ) {
            peerDao.insert(
                E2ePeerEntity(
                    address = address,
                    state = state,
                    updatedAt = 0L,
                    groupCapable = groupCapable,
                ),
            )
        }

        /**
         * A group conversation entity whose thread is [members], joined by `;`.
         * Round 73 — the id is stubbed too: the requester notes
         * each sent request under the group conversation id (see
         * [PresenceManager.noteGroupBootRequested]).
         */
        fun groupConversation(vararg members: String, id: Long = 21L): ConversationEntity {
            val entity = mockk<ConversationEntity>()
            every { entity.id } returns id
            every { entity.addressesCsv } returns members.joinToString(";")
            every { entity.inVault } returns false
            every { entity.lastMessageAt } returns System.currentTimeMillis()
            return entity
        }
    }

    @Test
    fun `boot sends one request per encrypted 1-1 peer`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)
        harness.addPeer(CAROL, E2ePeerState.ENCRYPTED)

        val sent = harness.requester.requestOnBoot()

        assertThat(sent).isEqualTo(2)
        assertThat(harness.sender.sent).hasSize(2)
        val bobSend = harness.sender.sent.first { it.address == BOB }
        assertThat(bobSend.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(bobSend.kind).isEqualTo(DataSmsKind.BOOT_STATUS_REQUEST)
        assertThat(BootStatusRequestPacket.decode(bobSend.data)).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = true),
        )
    }

    @Test
    fun `a sent request is noted so its answer reads as a boot answer`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)
        harness.addPeer(CAROL, E2ePeerState.ENCRYPTED)

        harness.requester.requestOnBoot()

        // The note is stamped at send time: an answer arriving
        // now is inside the window, for both peers — and for no
        // peer that was never asked.
        val nowMs = System.currentTimeMillis()
        assertThat(harness.presenceManager.isBootAnswer(CONV_BOB, nowMs)).isTrue()
        assertThat(harness.presenceManager.isBootAnswer(CONV_CAROL, nowMs)).isTrue()
        assertThat(harness.presenceManager.isBootAnswer(999L, nowMs)).isFalse()
    }

    @Test
    fun `a second call in the same boot sends nothing`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(1)
        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).hasSize(1)
    }

    // Round 72 — presence is always requested: receiving it
    // is never gated on our own toggle (the toggle controls
    // whether this phone SENDS presence, not whether it sees
    // the peer's), so even with both toggles off the request
    // goes out asking for presence.
    @Test
    fun `both toggles off still asks for presence`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = false)
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(1)
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(BootStatusRequestPacket.decode(harness.sender.sent.single().data)).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = false),
        )
    }

    @Test
    fun `presence off still asks for presence`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = true)
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        harness.requester.requestOnBoot()

        assertThat(harness.sender.sent).hasSize(1)
        assertThat(BootStatusRequestPacket.decode(harness.sender.sent.single().data)).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = true),
        )
    }

    @Test
    fun `read receipts off asks for presence only`() = runTest {
        val harness = Harness(presenceIndicators = true, readReceipts = false)
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        harness.requester.requestOnBoot()

        assertThat(harness.sender.sent).hasSize(1)
        assertThat(BootStatusRequestPacket.decode(harness.sender.sent.single().data)).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = true, readRequested = false),
        )
    }

    @Test
    fun `peers without a live session are skipped`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.PROBING)
        harness.addPeer(CAROL, E2ePeerState.NOT_RELAY)
        harness.addPeer(DAVE, E2ePeerState.UNKNOWN)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `an encrypted peer with no 1-1 thread is skipped`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)
        harness.addPeer(DAVE, E2ePeerState.ENCRYPTED)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(1)
        assertThat(harness.sender.sent.map { it.address }).containsExactly(BOB)
    }

    @Test
    fun `a refused send is a silent no-op`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)
        harness.sender.result = false

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
    }

    @Test
    fun `boot sends one group request per member of each encrypted group`() = runTest {
        val harness = Harness()
        // Group-only members: no 1:1 thread (the lookup is
        // unstubbed, so the 1:1 pass skips them) — only the
        // group pass reaches them.
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))
        coEvery { harness.groupSessions.resolveMemberList(listOf(EVE, FRANK)) } returns
            listOf(EVE, FRANK, OWN)

        val sent = harness.requester.requestOnBoot()

        assertThat(sent).isEqualTo(2)
        assertThat(harness.sender.sent).hasSize(2)
        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.GROUP_BOOT_STATUS_REQUEST,
            DataSmsKind.GROUP_BOOT_STATUS_REQUEST,
        )
        val expectedGroupId = E2eGroupWireFormat.deriveGroupIdHex(listOf(EVE, FRANK, OWN))
        for (send in harness.sender.sent) {
            assertThat(send.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
            assertThat(GroupBootStatusRequestPacket.decode(send.data)).isEqualTo(
                GroupBootStatusRequestPacket.Decoded(
                    groupIdHex = expectedGroupId,
                    presenceRequested = true,
                    readRequested = true,
                ),
            )
        }
    }

    @Test
    fun `a group that is still setting up earns no requests`() = runTest {
        val harness = Harness()
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.PROBING)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a group with a member that is not group-capable earns no requests`() = runTest {
        val harness = Harness()
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = false)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a group whose member list cannot be resolved is skipped`() = runTest {
        val harness = Harness()
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))
        // The harness default leaves resolveMemberList at null —
        // our own number is unknown and no distribution is stored.

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a member with a 1-1 thread gets both a 1-1 and a group request`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(CAROL, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(BOB, CAROL))
        coEvery { harness.groupSessions.resolveMemberList(listOf(BOB, CAROL)) } returns
            listOf(BOB, CAROL, OWN)

        val sent = harness.requester.requestOnBoot()

        assertThat(sent).isEqualTo(4)
        assertThat(harness.sender.sent.filter { it.kind == DataSmsKind.BOOT_STATUS_REQUEST })
            .hasSize(2)
        val groupSends = harness.sender.sent.filter {
            it.kind == DataSmsKind.GROUP_BOOT_STATUS_REQUEST
        }
        assertThat(groupSends).hasSize(2)
        val expectedGroupId = E2eGroupWireFormat.deriveGroupIdHex(listOf(BOB, CAROL, OWN))
        assertThat(groupSends.map { GroupBootStatusRequestPacket.decode(it.data)?.groupIdHex })
            .containsExactly(expectedGroupId, expectedGroupId)
    }

    @Test
    fun `a second call sends no group requests either`() = runTest {
        val harness = Harness()
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))
        coEvery { harness.groupSessions.resolveMemberList(listOf(EVE, FRANK)) } returns
            listOf(EVE, FRANK, OWN)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(2)
        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).hasSize(2)
    }

    // Round 72 — the group pass asks for presence too, even
    // with both toggles off (same rule as the 1:1 pass).
    @Test
    fun `both toggles off still asks for group presence`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = false)
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))
        coEvery { harness.groupSessions.resolveMemberList(listOf(EVE, FRANK)) } returns
            listOf(EVE, FRANK, OWN)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(2)
        assertThat(harness.sender.sent).hasSize(2)
        val expectedGroupId = E2eGroupWireFormat.deriveGroupIdHex(listOf(EVE, FRANK, OWN))
        for (sent in harness.sender.sent) {
            assertThat(GroupBootStatusRequestPacket.decode(sent.data)).isEqualTo(
                GroupBootStatusRequestPacket.Decoded(
                    groupIdHex = expectedGroupId,
                    presenceRequested = true,
                    readRequested = false,
                ),
            )
        }
    }

    @Test
    fun `a refused group send is a silent no-op`() = runTest {
        val harness = Harness()
        harness.addPeer(EVE, E2ePeerState.ENCRYPTED, groupCapable = true)
        harness.addPeer(FRANK, E2ePeerState.ENCRYPTED, groupCapable = true)
        coEvery { harness.conversationDao.snapshotGroupConversations() } returns
            listOf(harness.groupConversation(EVE, FRANK))
        coEvery { harness.groupSessions.resolveMemberList(listOf(EVE, FRANK)) } returns
            listOf(EVE, FRANK, OWN)
        harness.sender.result = false

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).hasSize(2)
        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
    }
}
