/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eAccountManager
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eSafetyNumber
import com.relay.sms.e2e.IdentityKeys
import com.relay.sms.sync.client.ClientActionSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Gap 8 — the verification sheet ViewModel in client mode: the
 * sheet shows the hub's mirrored safety number (never a local
 * re-derivation — the tablet holds no keys), and marking /
 * unmarking verified rides the `set_e2e_verified` frame instead
 * of the local store. Hub mode keeps deriving from the stored
 * keys and writing the flag locally.
 */
class E2eVerificationViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var peers: E2ePeerRepository
    private lateinit var accountManager: E2eAccountManager
    private lateinit var appSettings: FakeAppSettingsSource
    private lateinit var actionSender: ClientActionSender

    /** A settings source holding one mode (same fake as the Encryption settings tests). */
    private class FakeAppSettingsSource(mode: DeviceMode) : AppSettingsSource {
        private val current = AppSettings(mode = mode)
        override val flow: Flow<AppSettings> = flowOf(current)
        override val state: StateFlow<AppSettings> = MutableStateFlow(current)

        override suspend fun hydratedOrNull(): AppSettings? = current

        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            throw UnsupportedOperationException("not used here")
        }
    }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        peers = mockk()
        accountManager = mockk()
        actionSender = mockk()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(mode: DeviceMode) =
        E2eVerificationViewModel(
            peers,
            accountManager,
            FakeAppSettingsSource(mode).also { appSettings = it },
            actionSender,
            dispatcher,
        )

    private fun peer(
        address: String = ADDRESS,
        safetyNumber: String? = null,
        verified: Boolean = false,
        theirCurveKey: String? = null,
        theirEdKey: String? = null,
    ) = E2ePeerEntity(
        address = address,
        updatedAt = 1000L,
        safetyNumber = safetyNumber,
        verified = verified,
        theirCurveKey = theirCurveKey,
        theirEdKey = theirEdKey,
    )

    @Test fun `client mode shows the mirrored safety number and verified flag`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(
            safetyNumber = MIRRORED_NUMBER,
            verified = true,
        )

        val vm = viewModel(DeviceMode.CLIENT)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.safetyNumber).isEqualTo(MIRRORED_NUMBER)
        assertThat(vm.state.value.verified).isTrue()
        assertThat(vm.state.value.loading).isFalse()
        assertThat(vm.state.value.loadFailed).isFalse()
        coVerify(exactly = 0) { accountManager.identityKeys() }
    }

    @Test fun `client mode fails to load when the hub mirrored no number yet`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(safetyNumber = null)

        val vm = viewModel(DeviceMode.CLIENT)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.loadFailed).isTrue()
        assertThat(vm.state.value.safetyNumber).isNull()
        coVerify(exactly = 0) { accountManager.identityKeys() }
    }

    @Test fun `client mode markVerified goes through the hub and flips the flag`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(
            safetyNumber = MIRRORED_NUMBER,
            verified = false,
        )
        coEvery { actionSender.setE2eVerified(ADDRESS, true) } returns Outcome.Success(Unit)

        val vm = viewModel(DeviceMode.CLIENT)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()
        vm.markVerified()
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.verified).isTrue()
        coVerify { actionSender.setE2eVerified(ADDRESS, true) }
        coVerify(exactly = 0) { peers.setVerified(any(), any(), any()) }
    }

    @Test fun `client mode markVerified leaves the flag when the hub refuses`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(
            safetyNumber = MIRRORED_NUMBER,
            verified = false,
        )
        coEvery { actionSender.setE2eVerified(ADDRESS, true) } returns
            Outcome.Failure(AppError.Network())

        val vm = viewModel(DeviceMode.CLIENT)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()
        vm.markVerified()
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.verified).isFalse()
    }

    @Test fun `client mode removeVerification goes through the hub`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(
            safetyNumber = MIRRORED_NUMBER,
            verified = true,
        )
        coEvery { actionSender.setE2eVerified(ADDRESS, false) } returns Outcome.Success(Unit)

        val vm = viewModel(DeviceMode.CLIENT)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()
        vm.removeVerification()
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.verified).isFalse()
        coVerify { actionSender.setE2eVerified(ADDRESS, false) }
        coVerify(exactly = 0) { peers.setVerified(any(), any(), any()) }
    }

    @Test fun `hub mode still derives the number from the stored keys`() {
        val ours = IdentityKeys(ByteArray(32) { (it + 1).toByte() }, ByteArray(32) { (it + 2).toByte() })
        val curve = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 3).toByte() })
        val ed = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 4).toByte() })
        coEvery { peers.getPeer(ADDRESS) } returns peer(
            safetyNumber = MIRRORED_NUMBER,
            verified = true,
            theirCurveKey = curve,
            theirEdKey = ed,
        )
        coEvery { accountManager.identityKeys() } returns ours

        val vm = viewModel(DeviceMode.HUB)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()

        // The mirrored number is ignored on the hub: the number is
        // re-derived from the keys, never shown verbatim.
        assertThat(vm.state.value.safetyNumber)
            .isEqualTo(E2eSafetyNumber.deriveForPeer(ours, curve, ed))
        assertThat(vm.state.value.safetyNumber).isNotEqualTo(MIRRORED_NUMBER)
        assertThat(vm.state.value.verified).isTrue()
        assertThat(vm.state.value.loadFailed).isFalse()
    }

    @Test fun `hub mode markVerified still writes the local store`() {
        coEvery { peers.getPeer(ADDRESS) } returns peer(safetyNumber = MIRRORED_NUMBER)
        // `now` defaults to the call time, so it cannot match an
        // exact stub — match it with `any()`.
        coEvery { peers.setVerified(ADDRESS, true, any()) } returns Unit

        val vm = viewModel(DeviceMode.HUB)
        vm.open(ADDRESS)
        dispatcher.scheduler.advanceUntilIdle()
        vm.markVerified()
        dispatcher.scheduler.advanceUntilIdle()

        assertThat(vm.state.value.verified).isTrue()
        coVerify { peers.setVerified(ADDRESS, true, any()) }
        coVerify(exactly = 0) { actionSender.setE2eVerified(any(), any()) }
    }

    private companion object {
        const val ADDRESS = "+33612345678"
        const val MIRRORED_NUMBER = "11111 22222 33333 44444 55555 66666 77777 88888 99999 00000 11111 22222"
    }
}
