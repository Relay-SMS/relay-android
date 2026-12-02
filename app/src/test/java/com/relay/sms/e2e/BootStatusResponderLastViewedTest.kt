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
 * Round 73 — boot status check (answer side, boot-ping fix):
 * a `0x09` request earns a last-viewed frame (`0x0D`) right
 * after the STOP, carrying the persisted last time our user
 * viewed the thread — and NO frame when the thread was never
 * viewed. A `0x0A` group request earns the group frame
 * (`0x0E`) to every member, carrying the persisted last time
 * our user viewed the group thread. The frame follows the
 * presence gate (it IS presence information), and a group
 * answer reports only the GROUP thread — the 1:1 thread's
 * timestamp rides the 1:1 answer, not the group one.
 */
class BootStatusResponderLastViewedTest {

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
        const val OWN = "9999999999"
        const val CONV_BOB = 11L
        const val CONV_GROUP = 21L
        const val READ_UP_TO = 1_700_000_000_000L
        const val VIEWED_AT = 1_699_999_000_000L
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

        val responder = BootStatusResponder(
            presenceSender = PresenceSender(sender, groupSessions),
            readReceiptSender = ReadReceiptSender(sender, groupSessions),
            conversationRepo = repo,
            peers = peers,
            messageDao = messageDao,
            settings = FakeSettings(presenceIndicators, readReceipts),
            groupSessions = groupSessions,
            groupStateProvider = E2eGroupStateProvider(peers, FakeBlockedRepo()),
            lastViewedStore = FakeLastViewedStore(lastViewed),
            lastViewedSender = LastViewedSender(sender),
        )

        init {
            peerDao.peers[BOB] = E2ePeerEntity(
                address = BOB,
                state = E2ePeerState.ENCRYPTED,
                updatedAt = 0L,
            )
            coEvery { repo.findOneToOneConversationId(BOB) } returns CONV_BOB
            coEvery { messageDao.newestReadIncomingDate(CONV_BOB) } returns READ_UP_TO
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
    fun `a 1-1 answer sends the last-viewed frame with the persisted time`() = runTest {
        val harness = Harness(lastViewed = mapOf(CONV_BOB to VIEWED_AT))

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.PRESENCE,
            DataSmsKind.LAST_VIEWED,
            DataSmsKind.READ_RECEIPT,
        ).inOrder()
        val frame = harness.sender.sent.first { it.kind == DataSmsKind.LAST_VIEWED }
        assertThat(frame.address).isEqualTo(BOB)
        assertThat(LastViewedPacket.decode(frame.data)).isEqualTo(VIEWED_AT)
    }

    @Test
    fun `a 1-1 answer with a never-viewed thread sends no frame`() = runTest {
        val harness = Harness()

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.PRESENCE,
            DataSmsKind.READ_RECEIPT,
        ).inOrder()
    }

    @Test
    fun `presence off suppresses the STOP and the frame`() = runTest {
        val harness = Harness(
            presenceIndicators = false,
            lastViewed = mapOf(CONV_BOB to VIEWED_AT),
        )

        val answered = harness.responder.onStatusRequest(BOB, BOTH)

        assertThat(answered).isTrue()
        assertThat(harness.sender.sent.map { it.kind })
            .containsExactly(DataSmsKind.READ_RECEIPT)
    }

    @Test
    fun `a group answer sends the group frame with the persisted group time`() = runTest {
        val harness = Harness(lastViewed = mapOf(CONV_GROUP to VIEWED_AT))
        harness.setupGroup()

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        val frames = harness.sender.sent.filter { it.kind == DataSmsKind.LAST_VIEWED }
        assertThat(frames).hasSize(2)
        assertThat(frames.map { it.address }).containsExactly(BOB, CAROL)
        for (frame in frames) {
            val decoded = GroupLastViewedPacket.decode(frame.data)
            assertThat(decoded?.groupIdHex).isEqualTo(GROUP_ID)
            assertThat(decoded?.viewedAtMs).isEqualTo(VIEWED_AT)
        }
    }

    @Test
    fun `a group answer with a never-viewed group sends no frame`() = runTest {
        val harness = Harness()
        harness.setupGroup()

        val answered = harness.responder.onGroupStatusRequest(BOB, GROUP_BOTH)

        assertThat(answered).isTrue()
        // The 1:1 STOP plus the group STOP to both members, then
        // the group receipt to both members — no frame.
        assertThat(harness.sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.PRESENCE,
            DataSmsKind.PRESENCE,
            DataSmsKind.PRESENCE,
            DataSmsKind.READ_RECEIPT,
            DataSmsKind.READ_RECEIPT,
        ).inOrder()
    }
}
