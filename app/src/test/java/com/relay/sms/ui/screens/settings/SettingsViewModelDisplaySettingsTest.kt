/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.settings

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.security.AppLockManager
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.client.ClientActionSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Display-settings sync — the Appearance toggles and the preview-lines
 * picker route through [SettingsViewModel.setDisplaySetting]: an
 * optimistic local write, then the hub write-back in client mode, and
 * a revert to the previous value when the hub refuses (or the tablet
 * is offline).
 */
class SettingsViewModelDisplaySettingsTest {

    private val dispatcher = UnconfinedTestDispatcher()

    /** Instantane des reglages, mute par le faux depot comme le ferait DataStore. */
    private var stored = AppSettings()
    private val settingsFlow = MutableStateFlow(AppSettings())

    private val settings: SettingsRepository = mockk(relaxed = true) {
        every { flow } returns settingsFlow
        coEvery { hydratedOrNull() } answers { stored }
        coEvery { update(any()) } answers {
            stored = firstArg<(AppSettings) -> AppSettings>().invoke(stored)
            settingsFlow.value = stored
        }
    }

    private val actionSender: ClientActionSender = mockk(relaxed = true)

    private fun viewModel() = SettingsViewModel(
        settings = settings,
        telephonySyncManager = mockk(relaxed = true),
        defaultAppManager = mockk(relaxed = true),
        panic = mockk(relaxed = true),
        appLock = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        },
        blockedImporter = mockk(relaxed = true),
        conversationRepo = mockk(relaxed = true),
        e2ePeerRepository = mockk(relaxed = true),
        vaultPin = mockk(relaxed = true),
        context = mockk<Context>(relaxed = true),
        actionSender = actionSender,
    )

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `hub mode writes locally and never calls the sender`() = runTest(dispatcher) {
        val vm = viewModel()

        vm.setDisplaySetting("show_avatars", JsonPrimitive(false))
        advanceUntilIdle()

        assertThat(stored.conversations.showAvatars).isFalse()
        coVerify(exactly = 0) { actionSender.setDisplaySetting(any()) }
    }

    @Test
    fun `client mode sends the write-back and keeps the optimistic value on success`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        coEvery { actionSender.setDisplaySetting(any()) } returns Outcome.Success(Unit)
        val vm = viewModel()

        vm.setDisplaySetting("show_categories", JsonPrimitive(false))
        advanceUntilIdle()

        assertThat(stored.conversations.showCategories).isFalse()
        coVerify(exactly = 1) {
            actionSender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("show_categories", false),
            )
        }
    }

    @Test
    fun `client mode reverts the optimistic value when the hub refuses`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        coEvery { actionSender.setDisplaySetting(any()) } returns
            Outcome.Failure(AppError.Validation("Unknown display setting."))
        val vm = viewModel()

        vm.setDisplaySetting("show_avatars", JsonPrimitive(false))
        advanceUntilIdle()

        assertThat(stored.conversations.showAvatars).isTrue()
    }

    @Test
    fun `client mode reverts the optimistic value when offline`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        coEvery { actionSender.setDisplaySetting(any()) } returns
            Outcome.Failure(AppError.ClientOffline)
        val vm = viewModel()

        vm.setDisplaySetting("show_avatars", JsonPrimitive(false))
        advanceUntilIdle()

        assertThat(stored.conversations.showAvatars).isTrue()
    }

    @Test
    fun `preview_lines writes the count through the write-back`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        coEvery { actionSender.setDisplaySetting(any()) } returns Outcome.Success(Unit)
        val vm = viewModel()

        vm.setDisplaySetting("preview_lines", JsonPrimitive(1))
        advanceUntilIdle()

        assertThat(stored.conversations.previewLines).isEqualTo(1)
        coVerify(exactly = 1) {
            actionSender.setDisplaySetting(SyncProtocol.SetDisplaySetting.forPreviewLines(1))
        }
    }

    @Test
    fun `link previews writes through the write-back`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        coEvery { actionSender.setDisplaySetting(any()) } returns Outcome.Success(Unit)
        val vm = viewModel()

        vm.setDisplaySetting("link_previews_enabled", JsonPrimitive(false))
        advanceUntilIdle()

        assertThat(stored.conversations.linkPreviewsEnabled).isFalse()
        coVerify(exactly = 1) {
            actionSender.setDisplaySetting(
                SyncProtocol.SetDisplaySetting.forToggle("link_previews_enabled", false),
            )
        }
    }

    @Test
    fun `an unknown setting writes nothing and never calls the sender`() = runTest(dispatcher) {
        stored = AppSettings().copy(mode = DeviceMode.CLIENT)
        settingsFlow.value = stored
        val vm = viewModel()

        vm.setDisplaySetting("carrier_pigeon", JsonPrimitive(true))
        advanceUntilIdle()

        assertThat(stored).isEqualTo(AppSettings().copy(mode = DeviceMode.CLIENT))
        coVerify(exactly = 0) { actionSender.setDisplaySetting(any()) }
    }
}
