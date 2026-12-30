/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.direct.DirectExtrasManager
import com.relay.sms.direct.DirectExtrasPolicy
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Direct-state sync (2026-12-29) — the hub source: only
 * encrypted 1:1 peers with a known conversation appear, the
 * toggle rides inside the frame, and `direct_retry`
 * validates before it reaches the manager's manual path.
 */
class RepositoryDirectStateSyncSourceTest {

    private val manager = mockk<DirectExtrasManager>(relaxed = true)
    private val peerRepository = mockk<E2ePeerRepository>()
    private val conversationDao = mockk<ConversationDao>()
    private val settingsState = MutableStateFlow(AppSettings())
    private val settings = mockk<AppSettingsSource> {
        every { state } returns settingsState
    }

    private fun source() = RepositoryDirectStateSyncSource(
        directManager = dagger.Lazy { manager },
        peerRepository = peerRepository,
        conversationDao = conversationDao,
        settings = settings,
    )

    private fun conversation(id: Long, addressesCsv: String) =
        ConversationEntity(
            id = id,
            threadId = id,
            addressesCsv = addressesCsv,
            displayName = null,
            lastMessageAt = 0L,
            lastMessagePreview = null,
        )

    @Test
    fun `snapshot names only encrypted 1-1 peers with a conversation`() =
        runTest {
            coEvery { peerRepository.allPeers() } returns listOf(
                E2ePeerEntity("4845551234", E2ePeerState.ENCRYPTED, updatedAt = 0L),
                E2ePeerEntity("4845559999", E2ePeerState.NOT_RELAY, updatedAt = 0L),
                E2ePeerEntity("4845558888", E2ePeerState.ENCRYPTED, updatedAt = 0L),
            )
            coEvery {
                conversationDao.snapshotOneToOneConversations()
            } returns listOf(
                conversation(7L, "+1 (484) 555-1234"),
                // No conversation for 4845558888: skipped.
            )
            every { manager.diagnostics } returns MutableStateFlow(
                mapOf(
                    "4845551234" to DirectExtrasManager.DiagnosticStatus(
                        state = DirectExtrasPolicy.ConnectionState.CONNECTED,
                    ),
                ),
            )
            val frames = source().directStates()
            assertThat(frames).containsExactly(
                SyncProtocol.DirectState(
                    conversationId = "7",
                    address = "4845551234",
                    state = SyncProtocol.DirectState.CONNECTED,
                    retryAfterSeconds = null,
                    directEnabled = true,
                ),
            )
        }

    @Test
    fun `toggle off and client mode are carried honestly`() = runTest {
        coEvery { peerRepository.allPeers() } returns listOf(
            E2ePeerEntity("4845551234", E2ePeerState.ENCRYPTED, updatedAt = 0L),
        )
        coEvery {
            conversationDao.snapshotOneToOneConversations()
        } returns listOf(conversation(7L, "4845551234"))
        every { manager.diagnostics } returns MutableStateFlow(
            mapOf(
                "4845551234" to DirectExtrasManager.DiagnosticStatus(
                    state = DirectExtrasPolicy.ConnectionState.CONNECTED,
                ),
            ),
        )
        settingsState.value = AppSettings().let {
            it.copy(
                encryption = it.encryption.copy(directExtras = false),
            )
        }
        val off = source().directStates()
        assertThat(off).hasSize(1)
        assertThat(off.first().state)
            .isEqualTo(SyncProtocol.DirectState.NOT_CONNECTED)
        assertThat(off.first().directEnabled).isFalse()

        settingsState.value = AppSettings(mode = DeviceMode.CLIENT)
        assertThat(source().directStates()).isEmpty()
    }

    @Test
    fun `frame mapping reads backoff as reconnecting rounded up`() {
        val frame = directStateFrame(
            conversationId = 7L,
            address = "4845551234",
            status = DirectExtrasManager.DiagnosticStatus(
                state = DirectExtrasPolicy.ConnectionState.FAILED,
                retryAfterMs = 1_000L + 90_500L,
            ),
            directEnabled = true,
            nowMs = 1_000L,
        )
        assertThat(frame.state)
            .isEqualTo(SyncProtocol.DirectState.RECONNECTING)
        assertThat(frame.retryAfterSeconds).isEqualTo(91L)
    }

    @Test
    fun `retry validates then runs the manual path once`() = runTest {
        coEvery { conversationDao.findById(7L) } returns
            conversation(7L, "+1 (484) 555-1234")
        coEvery { peerRepository.state("4845551234") } returns
            E2ePeerState.ENCRYPTED
        val result = source().retryDirect(7L, "4845551234")
        assertThat(result.ok).isTrue()
        verify(exactly = 1) { manager.retryDirect("4845551234") }
    }

    @Test
    fun `retry refuses groups non-encrypted and mismatched addresses`() =
        runTest {
            coEvery { conversationDao.findById(8L) } returns
                conversation(8L, "4845551234;4845559999")
            assertThat(source().retryDirect(8L, "4845551234").code)
                .isEqualTo(SyncProtocol.MessageFailed.NOT_ONE_TO_ONE)

            coEvery { conversationDao.findById(7L) } returns
                conversation(7L, "4845551234")
            assertThat(source().retryDirect(7L, "4845550000").code)
                .isEqualTo(
                    SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                )

            coEvery { peerRepository.state("4845551234") } returns
                E2ePeerState.NOT_RELAY
            assertThat(source().retryDirect(7L, "4845551234").code)
                .isEqualTo("not_encrypted")
            verify(exactly = 0) { manager.retryDirect(any()) }
        }
}
