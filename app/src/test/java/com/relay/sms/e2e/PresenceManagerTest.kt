/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 67 — last active / presence (receive side): VIEWING
 * marks the peer active and stamps the activity time, STOP
 * clears the active mark but keeps the timestamp (the header
 * falls back to "Last seen …"), a lost STOP expires the active
 * mark after 45 s while the timestamp survives, and the toggle
 * drops incoming packets. Virtual time ([runTest]): the expiry
 * job runs on the test scope, so [advanceTimeBy] drives it
 * exactly.
 */
class PresenceManagerTest {

    private class FakeSettings(presenceIndicators: Boolean) : AppSettingsSource {
        private val value = AppSettings(
            encryption = EncryptionSettings(
                presenceIndicators = presenceIndicators,
            ),
        )
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings? = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private val conversationId = 7L

    @Test
    fun `VIEWING marks the peer active and stamps the time`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isNull()

        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
        assertThat(manager.activeConversationIds.value).containsExactly(conversationId)
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 1_000L)
    }

    @Test
    fun `STOP clears the active mark but keeps the timestamp`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 2_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        // The STOP stamps the time too: the peer was viewing until now.
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
        assertThat(manager.activeConversationIds.value).isEmpty()
    }

    @Test
    fun `a repeated STOP is a no-op and never errors`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        // Even a bare STOP stamps the activity: the peer was here.
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    @Test
    fun `a lost STOP expires the active mark after 45 seconds but keeps last seen`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        // A live viewer heartbeats every 20 s — just before the
        // expiry, still active.
        advanceTimeBy(44_999L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isTrue()

        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        // Expiry only ends "Active now": the timestamp survives
        // for "Last seen …".
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    @Test
    fun `a heartbeat re-arms the expiry`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        advanceTimeBy(20_000L)
        // The 20 s heartbeat lands: the peer must stay active
        // another full 45 s from here, not die at the first job.
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 21_000L)
        advanceTimeBy(44_999L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(21_000L)
        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(21_000L)
    }

    @Test
    fun `the toggle off drops incoming presence`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = false), this)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isNull()
        assertThat(manager.activeConversationIds.value).isEmpty()
        assertThat(manager.lastSeenMs.value).isEmpty()
    }

    @Test
    fun `two conversations are tracked independently`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val otherId = 8L
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        manager.onPresenceReceived(otherId, viewing = true, nowMs = 1_000L)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 2_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
        assertThat(manager.isActive(otherId)).isTrue()
        assertThat(manager.lastSeenMsFor(otherId)).isEqualTo(1_000L)
    }

    @Test
    fun `a STOP after expiry does not resurrect the active mark`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        advanceTimeBy(45_000L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 46_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(46_000L)
    }
}
