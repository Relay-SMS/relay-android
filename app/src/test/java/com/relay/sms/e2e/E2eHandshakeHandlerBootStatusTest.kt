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
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 70 — boot status check (receive side, end to end): a
 * `0x09` request arriving on the data-SMS path is recognised
 * before the handshake decode and answered with the existing
 * `0x06` / `0x07` packets — and feeding those response packets
 * back through the handler updates last-seen and marks messages
 * Read, via the existing receive paths. A blocked sender's
 * request is dropped, and a handler without a responder drops
 * the request silently.
 */
class E2eHandshakeHandlerBootStatusTest {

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
     * Round 73 — an in-memory [LastViewedStore]: the answer
     * reports nothing (never viewed — no frame). `record` is a
     * no-op — the responder only reads.
     */
    private class FakeLastViewedStore : LastViewedStore {
        override val flow: Flow<Map<Long, Long>> = flowOf(emptyMap())
        override suspend fun snapshot(): Map<Long, Long> = emptyMap()
        override suspend fun record(conversationId: Long, viewedAtMs: Long) = Unit
    }

    private companion object {
        const val READ_UP_TO = 1_700_000_000_000L
        const val GROUP_ID = "0123456789abcdef0123456789abcdef"
        val REQUEST_BOTH = BootStatusRequestPacket.encode(
            presenceRequested = true,
            readRequested = true,
        )
        val GROUP_REQUEST_BOTH = GroupBootStatusRequestPacket.encode(
            GROUP_ID,
            presenceRequested = true,
            readRequested = true,
        )
    }

    /** A responder wired to [sender], answering for [HANDLER_BOB] as an encrypted peer. */
    private fun responderFor(sender: RecordingDataSmsSender): BootStatusResponder {
        val peerDao = FakeE2ePeerDao()
        peerDao.peers[HANDLER_BOB] =
            E2ePeerEntity(address = HANDLER_BOB, state = E2ePeerState.ENCRYPTED, updatedAt = 0L)
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val messageDao = mockk<MessageDao>()
        coEvery { messageDao.newestReadIncomingDate(HANDLER_CONV_ID) } returns READ_UP_TO
        // Round 72 — the group sessions are shared by the
        // presence sender (its group STOP) and the responder
        // (its group target lookup).
        val groupSessions = mockk<E2eGroupSessionManager>()
        return BootStatusResponder(
            presenceSender = PresenceSender(sender, groupSessions),
            readReceiptSender = ReadReceiptSender(sender, mockk(relaxed = true)),
            conversationRepo = repo,
            peers = E2ePeerRepository(peerDao),
            messageDao = messageDao,
            settings = FakeSettings(presenceIndicators = true, readReceipts = true),
            // Round 71 — the group deps (never called on the
            // 1:1 path this helper serves).
            groupSessions = groupSessions,
            groupStateProvider = mockk(),
            // Round 73 — the last-viewed deps (never viewed
            // here, so no frame goes out on the 1:1 path).
            lastViewedStore = FakeLastViewedStore(),
            lastViewedSender = LastViewedSender(sender),
        )
    }

    /** A 1:1 lookup for [HANDLER_BOB], for the handler's receive branches. */
    private fun oneToOneRepo(): ConversationRepository {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        return repo
    }

    @Test
    fun `a status request is answered with the existing presence and receipt packets`() = runTest {
        val sender = RecordingDataSmsSender()
        val harness = E2eHandshakeHandlerHarness(bootStatusResponder = responderFor(sender))

        val handled = harness.handler.handleDataSms(HANDLER_BOB, REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        assertThat(sender.sent.map { it.kind }).containsExactly(
            DataSmsKind.PRESENCE,
            DataSmsKind.READ_RECEIPT,
        )
        assertThat(PresencePacket.decode(sender.sent[0].data)).isFalse()
        assertThat(ReadReceiptPacket.decode(sender.sent[1].data)).isEqualTo(READ_UP_TO)
    }

    @Test
    fun `the response packets update last seen and mark messages read`() = runTest {
        val sender = RecordingDataSmsSender()
        val harness = E2eHandshakeHandlerHarness(bootStatusResponder = responderFor(sender))
        harness.handler.handleDataSms(HANDLER_BOB, REQUEST_BOTH, 3, HANDLER_NOW)

        val manager = PresenceManager(this, null, null)
        val requesterHarness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            conversationRepo = oneToOneRepo(),
        )
        coEvery {
            requesterHarness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns 1

        val presence = sender.sent.first { it.kind == DataSmsKind.PRESENCE }
        val receipt = sender.sent.first { it.kind == DataSmsKind.READ_RECEIPT }
        assertThat(
            requesterHarness.handler.handleDataSms(HANDLER_BOB, presence.data, 3, HANDLER_NOW),
        ).isTrue()
        assertThat(
            requesterHarness.handler.handleDataSms(HANDLER_BOB, receipt.data, 3, HANDLER_NOW),
        ).isTrue()

        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
        coVerify {
            requesterHarness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, READ_UP_TO + 999L, HANDLER_NOW)
        }
    }

    @Test
    fun `a blocked sender earns silence, not an answer`() = runTest {
        val sender = RecordingDataSmsSender()
        val harness = E2eHandshakeHandlerHarness(
            blocked = setOf(HANDLER_BOB),
            bootStatusResponder = responderFor(sender),
        )

        val handled = harness.handler.handleDataSms(HANDLER_BOB, REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `a handler without a responder drops the request silently`() = runTest {
        val harness = E2eHandshakeHandlerHarness()

        val handled = harness.handler.handleDataSms(HANDLER_BOB, REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `a group status request is routed to the responder group path`() = runTest {
        val responder = mockk<BootStatusResponder>()
        coEvery { responder.onGroupStatusRequest(any(), any()) } returns true
        val harness = E2eHandshakeHandlerHarness(bootStatusResponder = responder)

        val handled = harness.handler.handleDataSms(HANDLER_BOB, GROUP_REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        coVerify {
            responder.onGroupStatusRequest(
                HANDLER_BOB,
                GroupBootStatusRequestPacket.Decoded(
                    groupIdHex = GROUP_ID,
                    presenceRequested = true,
                    readRequested = true,
                ),
            )
        }
    }

    @Test
    fun `a blocked sender group request earns silence, not an answer`() = runTest {
        val responder = mockk<BootStatusResponder>()
        val harness = E2eHandshakeHandlerHarness(
            blocked = setOf(HANDLER_BOB),
            bootStatusResponder = responder,
        )

        val handled = harness.handler.handleDataSms(HANDLER_BOB, GROUP_REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isFalse()
        coVerify(exactly = 0) { responder.onGroupStatusRequest(any(), any()) }
    }

    @Test
    fun `a handler without a responder drops the group request silently`() = runTest {
        val harness = E2eHandshakeHandlerHarness()

        val handled = harness.handler.handleDataSms(HANDLER_BOB, GROUP_REQUEST_BOTH, 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        assertThat(harness.sender.sent).isEmpty()
    }
}
