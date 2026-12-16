/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eNoticeStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Carrier episode clearing (Kristin 2026-12-15): ending the
 * episode must clear the banner/pill notices as well as the
 * timed pause — texting worked again and the toggle was off,
 * but the thread banner still claimed signals were paused
 * until the original 24-hour expiry.
 */
class CarrierSafeRecoveryTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val address = "+15551234567"

    private class FakeSettings(
        carrierSafe: Boolean,
        mode: DeviceMode = DeviceMode.HUB,
    ) : AppSettingsSource {
        private val value = MutableStateFlow(
            AppSettings().copy(
                mode = mode,
                sending = AppSettings().sending.copy(
                    carrierSafeMode = carrierSafe,
                ),
            ),
        )
        override val flow: Flow<AppSettings> = value
        override val state: StateFlow<AppSettings> = value
        override suspend fun hydratedOrNull(): AppSettings = value.value
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            value.value = transform(value.value)
        }
    }

    private fun noticeStore(): E2eNoticeStore {
        val store = mockk<E2eNoticeStore>()
        coEvery { store.clearCarrierBlocked() } returns 1
        return store
    }

    @Test
    fun `read or delivery proof after notice clears pause notices and mode`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        val settings = FakeSettings(carrierSafe = true)
        val notices = noticeStore()
        val recovery = CarrierSafeRecovery(settings, store, notices)

        // Watermark of a peer read receipt covering a message
        // sent after the notice (or a delivery report).
        val cleared = recovery.check(
            now = now + 5 * minute,
            deliveredMessageAt = now + minute,
        )

        assertThat(cleared).isTrue()
        assertThat(store.isAutomaticBlocked(now + 5 * minute)).isFalse()
        assertThat(store.isSignalBlocked(now + 5 * minute)).isFalse()
        assertThat(settings.state.value.sending.carrierSafeMode).isFalse()
        coVerify(exactly = 1) { notices.clearCarrierBlocked() }
    }

    @Test
    fun `proof covering only pre-notice messages clears nothing`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        val settings = FakeSettings(carrierSafe = true)
        val notices = noticeStore()
        val recovery = CarrierSafeRecovery(settings, store, notices)

        val cleared = recovery.check(
            now = now + 5 * minute,
            deliveredMessageAt = now - minute,
        )

        assertThat(cleared).isFalse()
        assertThat(store.isAutomaticBlocked(now + 5 * minute)).isTrue()
        assertThat(settings.state.value.sending.carrierSafeMode).isTrue()
        coVerify(exactly = 0) { notices.clearCarrierBlocked() }
    }

    @Test
    fun `reconcile clears stale banner state when toggle already off`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        // Signals resumed via override while the timed pause
        // and banner notices were left behind.
        store.allowSignalsAfterExplicitOverride(now + minute)
        val settings = FakeSettings(carrierSafe = false)
        val notices = noticeStore()
        val recovery = CarrierSafeRecovery(settings, store, notices)

        val cleared = recovery.reconcileCarrierSafeOff(now + 2 * minute)

        assertThat(cleared).isTrue()
        assertThat(store.isAutomaticBlocked(now + 2 * minute)).isFalse()
        coVerify(exactly = 1) { notices.clearCarrierBlocked() }
    }

    @Test
    fun `reconcile leaves a just-recorded notice and mode-on state alone`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        val notices = noticeStore()

        // Inside the fresh guard: the gate may not have flipped
        // Carrier-safe on yet.
        val fresh = CarrierSafeRecovery(
            FakeSettings(carrierSafe = false),
            store,
            notices,
        )
        assertThat(fresh.reconcileCarrierSafeOff(now + 1_000L)).isFalse()
        assertThat(store.isAutomaticBlocked(now + 1_000L)).isTrue()

        // Mode on: a live episode is never reconciled away.
        val modeOn = CarrierSafeRecovery(
            FakeSettings(carrierSafe = true),
            store,
            notices,
        )
        assertThat(modeOn.reconcileCarrierSafeOff(now + 5 * minute)).isFalse()
        assertThat(store.isAutomaticBlocked(now + 5 * minute)).isTrue()
        coVerify(exactly = 0) { notices.clearCarrierBlocked() }
    }

    @Test
    fun `manual clear ends episode and fresh notice re-enters cooldown`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        val notices = noticeStore()
        val recovery = CarrierSafeRecovery(
            FakeSettings(carrierSafe = false),
            store,
            notices,
        )

        recovery.clearEpisode(now + minute)
        assertThat(store.isAutomaticBlocked(now + minute)).isFalse()
        coVerify(exactly = 1) { notices.clearCarrierBlocked() }

        store.recordNotice(address, now + 2 * minute)
        assertThat(store.isAutomaticBlocked(now + 2 * minute)).isTrue()
        assertThat(store.isSignalBlocked(now + 2 * minute)).isTrue()
    }

    @Test
    fun `client mode never clears the hub episode`() = runTest {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        val notices = noticeStore()
        val recovery = CarrierSafeRecovery(
            FakeSettings(carrierSafe = false, mode = DeviceMode.CLIENT),
            store,
            notices,
        )

        assertThat(recovery.reconcileCarrierSafeOff(now + 5 * minute)).isFalse()
        assertThat(
            recovery.check(
                now = now + 5 * minute,
                deliveredMessageAt = now + minute,
            ),
        ).isFalse()
        assertThat(store.isAutomaticBlocked(now + 5 * minute)).isTrue()
        coVerify(exactly = 0) { notices.clearCarrierBlocked() }
    }
}
