/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Avatar-propagation self-heal — the profile-refresh
 * throttle is stamped only on an ACCEPTED send (a refused
 * request must not consume the 5-minute window), and
 * returning to an already-open thread re-fires the request
 * ([E2eProbeManager.onThreadVisible]) instead of only the
 * once-per-ViewModel thread-open trigger.
 */
class E2eProbeManagerProfileRequestTest {

    private class FakeSettings : AppSettingsSource {
        private val value = AppSettings()
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private class FakePeerProfileStore : PeerProfileStore {
        // Incomplete record: an avatar hash is held but its
        // file never arrived (avatarFile below returns null),
        // so the repair policy decides SEND. A complete
        // record would seed the clock and send nothing.
        override val flow: Flow<Map<String, PeerProfileStore.Record>> = flowOf(
            mapOf(ALICE to PeerProfileStore.Record("Alice", 1_000L, "aabbcc")),
        )

        override suspend fun applyIfNewer(
            peerAddress: String,
            displayName: String?,
            updatedAtMs: Long,
            avatarHashHex: String?,
        ): Boolean = true

        override suspend fun saveAvatar(peerAddress: String, bytes: ByteArray): File? = null

        override fun avatarFile(peerAddress: String): File? = null

        override suspend fun deleteAvatar(peerAddress: String) = Unit
    }

    private fun manager(
        scope: CoroutineScope,
        requester: BootStatusRequester,
    ): E2eProbeManager {
        val peerDao = FakeE2ePeerDao()
        peerDao.peers[ALICE] = E2ePeerEntity(
            address = ALICE,
            state = E2ePeerState.ENCRYPTED,
            updatedAt = 1_000L,
        )
        val conversationDao = mockk<ConversationDao>()
        val conversation = mockk<ConversationEntity>()
        every { conversation.addressesCsv } returns ALICE
        coEvery { conversationDao.findById(11L) } returns conversation
        val accountManager = E2eAccountManager(
            FakeE2eAccountDao(),
            FakeE2eCrypto("alice"),
            fakeKeyManager(),
        )
        return E2eProbeManager(
            conversationDao = conversationDao,
            blockedRepo = FakeBlockedRepo(),
            peers = E2ePeerRepository(peerDao),
            accountManager = lazyOf(accountManager),
            dataSmsSender = RecordingDataSmsSender(),
            settings = FakeSettings(),
            scope = scope,
            recorder = mockk(relaxed = true),
            mediaCapability = mockk(relaxed = true),
            peerProfileStore = FakePeerProfileStore(),
            bootStatusRequester = lazyOf(requester),
        )
    }

    @Test
    fun `a refused request does not consume the throttle, an accepted one does`() = runTest {
        var calls = 0
        val requester = mockk<BootStatusRequester>()
        coEvery {
            requester.requestProfile(any(), any(), any(), any(), any())
        } answers {
            calls++
            // First send refused by the radio, then accepted.
            calls > 1
        }
        val manager = manager(this, requester)

        manager.onThreadVisible(11L)
        advanceUntilIdle()
        assertThat(calls).isEqualTo(1)

        // Refused: the next visibility episode retries at once.
        manager.onThreadVisible(11L)
        advanceUntilIdle()
        assertThat(calls).isEqualTo(2)

        // Accepted: the 5-minute spacing now applies.
        manager.onThreadVisible(11L)
        advanceUntilIdle()
        assertThat(calls).isEqualTo(2)
    }

    @Test
    fun `concurrent open and visible triggers send one request`() = runTest {
        var calls = 0
        val requester = mockk<BootStatusRequester>()
        coEvery {
            requester.requestProfile(any(), any(), any(), any(), any())
        } coAnswers {
            calls++
            // Hold the first send open so the second trigger
            // races it, as thread-open + thread-visible do on
            // a first open (duplicate requests 15 ms apart).
            delay(1_000L)
            true
        }
        val manager = manager(this, requester)

        manager.onThreadVisible(11L)
        manager.onThreadVisible(11L)
        advanceUntilIdle()

        assertThat(calls).isEqualTo(1)
    }

    private companion object {
        const val ALICE = "+33612345678"
    }
}
