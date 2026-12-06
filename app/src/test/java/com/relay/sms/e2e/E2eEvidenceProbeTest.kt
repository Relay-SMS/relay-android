/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.purge.MS_PER_DAY
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The evidence probe (invite link / first-text marker): proof the
 * sender runs Relay, so discovery OFF and an exhausted budget do
 * not gate it and it carries the manual wire flag — while blocked,
 * invalid, already-ENCRYPTED, and the one-per-day throttle still
 * refuse. Data SMS only, never a visible `RLYH:` text.
 */
class E2eEvidenceProbeTest {

    private companion object {
        const val ALICE = "+33612345678"
        const val NOW = 1_800_000_000_000L
    }

    private class SettingsWithDiscovery(
        private val autoDiscover: Boolean,
    ) : AppSettingsSource {
        private val value = AppSettings(
            encryption = EncryptionSettings(autoDiscoverRelayContacts = autoDiscover),
        )
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private class Harness(
        val peerDao: FakeE2ePeerDao = FakeE2ePeerDao(),
        val sender: RecordingDataSmsSender = RecordingDataSmsSender(),
        val blocked: FakeBlockedRepo = FakeBlockedRepo(),
        autoDiscover: Boolean = false,
        scope: CoroutineScope,
    ) {
        val peers = E2ePeerRepository(peerDao)
        val accountManager = E2eAccountManager(
            FakeE2eAccountDao(),
            FakeE2eCrypto("alice"),
            fakeKeyManager(),
        )
        val manager = E2eProbeManager(
            conversationDao = mockk<ConversationDao>(),
            blockedRepo = blocked,
            peers = peers,
            accountManager = lazyOf(accountManager),
            dataSmsSender = sender,
            settings = SettingsWithDiscovery(autoDiscover),
            scope = scope,
            recorder = mockk(relaxed = true),
            mediaCapability = mockk(relaxed = true),
            bootStatusRequester = lazyOf(mockk<BootStatusRequester>()),
        )

        fun seedPeer(
            state: E2ePeerState = E2ePeerState.UNKNOWN,
            attempts: Int = 0,
            windowStartedAt: Long? = null,
            lastProbeAt: Long? = null,
        ) {
            peerDao.peers[ALICE] = E2ePeerEntity(
                address = ALICE,
                state = state,
                probeAttempts = attempts,
                windowStartedAt = windowStartedAt,
                lastProbeAt = lastProbeAt,
                updatedAt = NOW,
            )
        }
    }

    @Test
    fun `evidence probes with discovery off and carries the manual flag`() = runTest {
        val harness = Harness(scope = this, autoDiscover = false)

        val probed = harness.manager.probeForEvidence(ALICE, null)

        assertThat(probed).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.sender.sentTexts).isEmpty()
        val packet = E2eHandshake.decode(harness.sender.sent.single().data)
        assertThat(packet).isInstanceOf(E2eHandshake.HandshakePacket.Probe::class.java)
        assertThat((packet as E2eHandshake.HandshakePacket.Probe).manual).isTrue()
    }

    @Test
    fun `evidence probes past an exhausted budget without flipping not-relay`() = runTest {
        val harness = Harness(scope = this, autoDiscover = false)
        harness.seedPeer(
            attempts = 3,
            windowStartedAt = NOW - MS_PER_DAY,
            lastProbeAt = NOW - 2 * MS_PER_DAY,
        )

        val probed = harness.manager.probeAddress(
            ALICE,
            null,
            now = NOW,
            trigger = ProbeTrigger.RELAY_EVIDENCE,
            evidence = true,
        )

        assertThat(probed).isTrue()
        assertThat(harness.peerDao.peers[ALICE]?.state)
            .isNotEqualTo(E2ePeerState.NOT_RELAY)
    }

    @Test
    fun `evidence throttle refuses a second probe within a day`() = runTest {
        val harness = Harness(scope = this, autoDiscover = false)
        harness.seedPeer(lastProbeAt = NOW - 60_000L)

        val probed = harness.manager.probeAddress(
            ALICE,
            null,
            now = NOW,
            trigger = ProbeTrigger.RELAY_EVIDENCE,
            evidence = true,
        )

        assertThat(probed).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `evidence never probes an encrypted peer`() = runTest {
        val harness = Harness(scope = this, autoDiscover = false)
        harness.seedPeer(state = E2ePeerState.ENCRYPTED)

        val probed = harness.manager.probeForEvidence(ALICE, null)

        assertThat(probed).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }

    @Test
    fun `evidence never probes a blocked or invalid address`() = runTest {
        val blockedHarness = Harness(
            scope = this,
            blocked = FakeBlockedRepo(setOf(ALICE)),
        )
        assertThat(blockedHarness.manager.probeForEvidence(ALICE, null)).isFalse()
        assertThat(blockedHarness.sender.sent).isEmpty()

        val harness = Harness(scope = this)
        assertThat(harness.manager.probeForEvidence("12345", null)).isFalse()
        assertThat(harness.sender.sent).isEmpty()
    }
}
