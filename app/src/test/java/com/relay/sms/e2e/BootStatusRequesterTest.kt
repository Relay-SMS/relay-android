/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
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
 * Round 70 — boot status check (send side): one `0x09` request
 * goes out per encrypted 1:1 peer on boot, with the flags from
 * this phone's toggles — and never twice in one boot, never to
 * a peer without a session or without a 1:1 thread, and never
 * when both toggles are off. A peer whose radio refuses the send
 * is a silent no-op, not an error.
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

        val requester = BootStatusRequester(
            peers = E2ePeerRepository(peerDao),
            conversationRepo = repo,
            dataSmsSender = sender,
            settings = FakeSettings(presenceIndicators, readReceipts),
        )

        init {
            coEvery { repo.findOneToOneConversationId(BOB) } returns CONV_BOB
            coEvery { repo.findOneToOneConversationId(CAROL) } returns CONV_CAROL
            coEvery { repo.findOneToOneConversationId(DAVE) } returns null
        }

        suspend fun addPeer(address: String, state: E2ePeerState) {
            peerDao.insert(E2ePeerEntity(address = address, state = state, updatedAt = 0L))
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
    fun `a second call in the same boot sends nothing`() = runTest {
        val harness = Harness()
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(1)
        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).hasSize(1)
    }

    @Test
    fun `both toggles off sends nothing at all`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = false)
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        assertThat(harness.requester.requestOnBoot()).isEqualTo(0)
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `presence off asks for read state only`() = runTest {
        val harness = Harness(presenceIndicators = false, readReceipts = true)
        harness.addPeer(BOB, E2ePeerState.ENCRYPTED)

        harness.requester.requestOnBoot()

        assertThat(harness.sender.sent).hasSize(1)
        assertThat(BootStatusRequestPacket.decode(harness.sender.sent.single().data)).isEqualTo(
            BootStatusRequestPacket.Decoded(presenceRequested = false, readRequested = true),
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
}
