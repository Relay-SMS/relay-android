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
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 70 — boot status check (answer side): a `0x09` request
 * earns a STOP presence packet and a fresh read receipt with the
 * newest READ incoming date — each suppressed when its toggle is
 * off, and silence when there is no session, no 1:1 thread, or
 * nothing read yet. A peer whose phone is unreachable never
 * answers, and that is a silent no-op on both sides.
 *
 * Round 71 — groups: a `0x0A` request earns a STOP presence
 * packet to the requester and a fresh GROUP read receipt for the
 * group — each suppressed when its toggle is off, and silence
 * when there is no session, no group, the requester is not a
 * member, the group is not encrypted, or nothing has been read
 * yet.
 */
class BootStatusResponderTest {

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

    /**
     * Round 73 — an in-memory [LastViewedStore]: the map the
     * answer reports, fixed at construction. `record` is a
     * no-op — the responder only reads.
     */
    private class FakeLastViewedStore(
        private val values: Map<Long, Long>,
    ) : LastViewedStore {
        override val flow: Flow<Map<Long, Long>> = flowOf(values)
        override suspend fun snapshot(): Map<Long, Long> = values
        override suspend fun record(conversationId: Long, viewedAtMs: Long) = Unit
    }

    private companion object {
        const val BOB = "1111111111"
        const val CAROL = "2222222222"
        const val EVE = "4444444444"
        const val OWN = "9999999999"
        const val CONV_BOB = 11L
        const val CONV_GROUP = 21L
        const val READ_UP_TO = 1_700_000_000_000L
        val BOTH = BootStatusRequestPacket.Decoded(
            presenceRequested = true,
            readRequested = true,
        )
        val GROUP_ID = E2eGroupWireFormat.deriveGroupIdHex(listOf(BOB, CAROL, OWN))
        val GROUP_BOTH = GroupBootStatusRequestPacket.Decoded(
            groupIdHex = GROUP_ID,
            presenceRequested = true,
            readRequested = true,
        )
    }

    private class Harness(
        presenceIndicators: Boolean = true,
        readReceipts: Boolean = true,
        peerState: E2ePeerState = E2ePeerState.ENCRYPTED,
        conversationId: Long? = CONV_BOB,
        readUpTo: Long = READ_UP_TO,
        // Round 73 — the persisted last-viewed times the answer
        // reports: empty by default (never viewed — no frame).
        lastViewed: Map<Long, Long> = emptyMap(),
    ) {
        val sender = RecordingDataSmsSender()
        val messageDao = mockk<MessageDao>()
        val repo = mockk<ConversationRepository>()
        val peerDao = FakeE2ePeerDao()
        val groupSessions = mockk<E2eGroupSessionManager>()
        val peers = E2ePeerRepository(peerDao)
        val lastViewedStore: LastViewedStore = FakeLastViewedStore(lastViewed)

        val responder = BootStatusResponder(
            presenceSender = PresenceSender(sender, groupSessions),
            readReceiptSender = ReadReceiptSender(sender, groupSessions),
            conversationRepo = repo,
            peers = peers,
            messageDao = messageDao,
            settings = FakeSettings(presenceIndicators, readReceipts),
            groupSessions = groupSessions,
            groupStateProvider = E2eGroupStateProvider(peers, FakeBlockedRepo()),
            lastViewedStore = lastViewedStore,
            lastViewedSender = LastViewedSender(sender),
        )

        init {
            peerDao.peers[BOB] = E2ePeerEntity(address = BOB, state = peerState, updatedAt = 0L)
            coEvery { repo.findOneToOneConversationId(BOB) } returns conversationId
            coEvery { messageDao.newestReadIncomingDate(CONV_BOB) } returns readUpTo
        }

        /**
         * Stubs the group answer path for the [BOB] + [CAROL]
         * group: both members encrypted + group-capable, the
         * group id resolving to [CONV_GROUP], with [READ_UP_TO]
         * read. The group receipt fans out to both members.
         */
        fun setupGroup() {
            peerDao.peers[BOB] = E2ePeerEntity(
                address = BOB,
                state = E2ePeerState.ENCRYPTED,
                updatedAt = 0L,
                groupCapable = true,
            )
            peerDao.peers[CAROL] = E2ePeerEntity(
                address = CAROL,
                state = E2ePeerState.ENCRYPTED,
                updatedAt = 0L,
                groupCapable = true,
            )
            coEvery { groupSessions.conversationIdForGroup(GROUP_ID, null) } returns CONV_GROUP
            val conversation = mockk<Conversation>()
            every { conversation.addresses } returns
                listOf(PhoneAddress.of(BOB), PhoneAddress.of(CAROL))
            coEvery { repo.findById(CONV_GROUP) } returns conversation
            coEvery { messageDao.newestReadIncomingDate(CONV_GROUP) } returns READ_UP_TO
            coEvery { groupSessions.resolveMemberList(listOf(BOB, CAROL)) } returns
                listOf(BOB, CAROL, OWN)
        }
    }

    @Test
    fun `a request earns a STOP presence and a fresh receipt`() = runTest {
        val harness = Harness()

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent).hasSize(2)
        val presence = harness.sender.sent.first { it.kind == DataSmsKind.PRESENCE }
        assertThat(PresencePacket.decode(presence.data)).isFalse()
        val receipt = harness.sender.sent.first { it.kind == DataSmsKind.READ_RECEIPT }
        assertThat(ReadReceiptPacket.decode(receipt.data)).isEqualTo(READ_UP_TO)
    }

    @Test
    fun `presence off suppresses the presence reply only`() = runTest {
        val harness = Harness(presenceIndicators = false)

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(DataSmsKind.READ_RECEIPT)
    }

    @Test
    fun `read receipts off suppresses the receipt reply only`() = runTest {
        val harness = Harness(readReceipts = false)

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(DataSmsKind.PRESENCE)
    }

    @Test
    fun `a request that asks for read state only gets a receipt only`() = runTest {
        val harness = Harness()

        harness.responder.onStatusRequest(
            BOB,
            BootStatusRequestPacket.Decoded(presenceRequested = false, readRequested = true),
        )

        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(DataSmsKind.READ_RECEIPT)
    }

    @Test
    fun `both toggles off answers nothing`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = false)

        assertThat(harness.responder.onStatusRequest(BOB, BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a peer without a live session earns silence`() = runTest {
        val harness = Harness(peerState = E2ePeerState.PROBING)

        assertThat(harness.responder.onStatusRequest(BOB, BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a peer with no 1-1 thread earns silence`() = runTest {
        val harness = Harness(conversationId = null)

        assertThat(harness.responder.onStatusRequest(BOB, BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `nothing read yet earns a presence reply but no receipt`() = runTest {
        val harness = Harness(readUpTo = 0L)

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(DataSmsKind.PRESENCE)
    }

    @Test
    fun `a refused send is a silent no-op`() = runTest {
        val harness = Harness()
        harness.sender.result = false

        assertThat(harness.responder.onStatusRequest(BOB, BOTH)).isFalse()
        assertThat(harness.sender.sent).hasSize(2)
    }

    // Round 72 — a group request earns BOTH stops: the 1:1
    // STOP to the requester (their 1:1 last-seen) and the group
    // STOP to every member (their group thread's last-seen),
    // plus the group receipt to every member.
    @Test
    fun `a group request earns a STOP presence and a group receipt to every member`() = runTest {
        val harness = Harness()
        harness.setupGroup()

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent).hasSize(5)
        val presence = harness.sender.sent.filter { it.kind == DataSmsKind.PRESENCE }
        assertThat(presence).hasSize(3)
        // The 1:1 STOP to the requester, first.
        assertThat(presence[0].address).isEqualTo(BOB)
        assertThat(PresencePacket.decode(presence[0].data)).isFalse()
        // The group STOPs, one per member.
        assertThat(presence.subList(1, 3).map { it.address }).containsExactly(BOB, CAROL)
        for (groupStop in presence.subList(1, 3)) {
            val decoded = GroupPresencePacket.decode(groupStop.data)
            assertThat(decoded?.groupIdHex).isEqualTo(GROUP_ID)
            assertThat(decoded?.viewing).isFalse()
        }
        val receipts = harness.sender.sent.filter { it.kind == DataSmsKind.READ_RECEIPT }
        assertThat(receipts.map { it.address }).containsExactly(BOB, CAROL)
        for (receipt in receipts) {
            val decoded = GroupReadReceiptPacket.decode(receipt.data)
            assertThat(decoded?.groupIdHex).isEqualTo(GROUP_ID)
            assertThat(decoded?.readUpToMs).isEqualTo(READ_UP_TO)
        }
    }

    @Test
    fun `presence off suppresses the group presence reply only`() = runTest {
        val harness = Harness(presenceIndicators = false)
        harness.setupGroup()

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.READ_RECEIPT,
            DataSmsKind.READ_RECEIPT,
        )
    }

    @Test
    fun `read receipts off suppresses the group receipt reply only`() = runTest {
        val harness = Harness(readReceipts = false)
        harness.setupGroup()

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        // The 1:1 STOP plus the group STOP to both members.
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(
                DataSmsKind.PRESENCE,
                DataSmsKind.PRESENCE,
                DataSmsKind.PRESENCE,
            )
    }

    @Test
    fun `a group request that asks for read state only gets receipts only`() = runTest {
        val harness = Harness()
        harness.setupGroup()

        harness.responder.onGroupStatusRequest(
            BOB,
            GroupBootStatusRequestPacket.Decoded(
                groupIdHex = GROUP_ID,
                presenceRequested = false,
                readRequested = true,
            ),
        )

        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.READ_RECEIPT,
            DataSmsKind.READ_RECEIPT,
        )
    }

    @Test
    fun `both toggles off answers nothing for a group either`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = false)
        harness.setupGroup()

        assertThat(harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a request about an unknown group earns silence`() = runTest {
        val harness = Harness()
        // No setupGroup: the group id resolves to nothing.

        assertThat(harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a request from a peer who is not a group member earns silence`() = runTest {
        val harness = Harness()
        harness.setupGroup()
        harness.peerDao.peers[EVE] = E2ePeerEntity(
            address = EVE,
            state = E2ePeerState.ENCRYPTED,
            updatedAt = 0L,
            groupCapable = true,
        )

        assertThat(harness.responder.onGroupStatusRequest(EVE, GROUP_BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a group that is not encrypted earns silence`() = runTest {
        val harness = Harness()
        harness.setupGroup()
        harness.peerDao.peers[CAROL] = E2ePeerEntity(
            address = CAROL,
            state = E2ePeerState.PROBING,
            updatedAt = 0L,
        )

        assertThat(harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a group request from a peer without a live session earns silence`() = runTest {
        val harness = Harness(peerState = E2ePeerState.PROBING)
        harness.setupGroup()
        harness.peerDao.peers[BOB] = E2ePeerEntity(
            address = BOB,
            state = E2ePeerState.PROBING,
            updatedAt = 0L,
        )

        assertThat(harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `nothing read yet in the group earns a presence reply but no receipt`() = runTest {
        val harness = Harness()
        harness.setupGroup()
        coEvery { harness.messageDao.newestReadIncomingDate(CONV_GROUP) } returns 0L

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        // The 1:1 STOP plus the group STOP to both members.
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(
                DataSmsKind.PRESENCE,
                DataSmsKind.PRESENCE,
                DataSmsKind.PRESENCE,
            )
    }

    @Test
    fun `a refused group send is a silent no-op`() = runTest {
        val harness = Harness()
        harness.setupGroup()
        harness.sender.result = false

        assertThat(harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)).isFalse()
        // Round 72 — the group STOP (0x0C) to both members rides
        // along: 1:1 STOP + 2 group STOPs + 2 receipts.
        assertThat(harness.sender.sent).hasSize(5)
    }
}
