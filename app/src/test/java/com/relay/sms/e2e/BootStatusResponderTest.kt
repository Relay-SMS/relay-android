/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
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

    private companion object {
        const val BOB = "1111111111"
        const val CONV_BOB = 11L
        const val READ_UP_TO = 1_700_000_000_000L
        val BOTH = BootStatusRequestPacket.Decoded(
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
    ) {
        val sender = RecordingDataSmsSender()
        val messageDao = mockk<MessageDao>()
        val repo = mockk<ConversationRepository>()
        val peerDao = FakeE2ePeerDao()

        val responder = BootStatusResponder(
            presenceSender = PresenceSender(sender),
            readReceiptSender = ReadReceiptSender(sender, mockk(relaxed = true)),
            conversationRepo = repo,
            peers = E2ePeerRepository(peerDao),
            messageDao = messageDao,
            settings = FakeSettings(presenceIndicators, readReceipts),
        )

        init {
            peerDao.peers[BOB] = E2ePeerEntity(address = BOB, state = peerState, updatedAt = 0L)
            coEvery { repo.findOneToOneConversationId(BOB) } returns conversationId
            coEvery { messageDao.newestReadIncomingDate(CONV_BOB) } returns readUpTo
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
}
