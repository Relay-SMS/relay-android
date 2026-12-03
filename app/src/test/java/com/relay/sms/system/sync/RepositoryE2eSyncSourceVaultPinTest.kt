/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.SecuritySettings
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Vault-PIN sync — the `vault_pin` snapshot glue: the gate is
 * enabled only when the flag is on AND a verifier is stored,
 * and only the salted verifier material crosses (never a raw
 * PIN — none is stored). The harness lives in
 * RepositoryE2eSyncSourceHarness.
 */
class RepositoryE2eSyncSourceVaultPinTest {

    private val salt = ByteArray(16) { it.toByte() }
    private val hash = ByteArray(32) { (it + 32).toByte() }

    private fun storeWith(snapshot: SecurityStore.PinSnapshot?): SecurityStore {
        val store = mockk<SecurityStore>()
        coEvery { store.vaultPinSnapshot() } returns snapshot
        every { store.vaultPinFlow } returns flowOf(snapshot)
        return store
    }

    private fun settingsWith(flag: Boolean): AppSettings =
        AppSettings(security = SecuritySettings(vaultPinEnabled = flag))

    @Test fun `vaultPin sends the verifier when the gate is on`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness(
            securityStore = storeWith(SecurityStore.PinSnapshot(salt, hash, 210_000)),
        )
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(flag = true)

        val frame = harness.source.vaultPin()

        assertThat(frame).isEqualTo(
            SyncProtocol.VaultPin(
                enabled = true,
                verifier = SyncProtocol.VaultPinVerifier(
                    algorithm = "PBKDF2-HMAC-SHA512",
                    saltBase64 = Base64.getEncoder().encodeToString(salt),
                    hashBase64 = Base64.getEncoder().encodeToString(hash),
                    iterations = 210_000,
                ),
            ),
        )
    }

    @Test fun `vaultPin sends disabled with no verifier when the flag is off`() = runTest {
        // An orphan hash (flag OFF) gates nothing and its
        // verifier is not sent.
        val harness = RepositoryE2eSyncSourceHarness(
            securityStore = storeWith(SecurityStore.PinSnapshot(salt, hash, 210_000)),
        )
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(flag = false)

        assertThat(harness.source.vaultPin()).isEqualTo(
            SyncProtocol.VaultPin(enabled = false, verifier = null),
        )
    }

    @Test fun `vaultPin sends disabled when the flag is on but no verifier is stored`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness(securityStore = storeWith(null))
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(flag = true)

        assertThat(harness.source.vaultPin()).isEqualTo(
            SyncProtocol.VaultPin(enabled = false, verifier = null),
        )
    }

    @Test fun `vaultPin is null when the settings are unreadable`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness(
            securityStore = storeWith(SecurityStore.PinSnapshot(salt, hash, 210_000)),
        )
        coEvery { harness.settings.hydratedOrNull() } returns null

        assertThat(harness.source.vaultPin()).isNull()
    }

    @Test fun `vaultPin is null without a security store`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()

        assertThat(harness.source.vaultPin()).isNull()
    }

    @Test fun `observeVaultPin maps the flag and verifier flows`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness(
            securityStore = storeWith(SecurityStore.PinSnapshot(salt, hash, 300_000)),
        )
        every { harness.settings.flow } returns flowOf(settingsWith(flag = true))

        val frame = harness.source.observeVaultPin().first()

        assertThat(frame.enabled).isTrue()
        assertThat(frame.verifier?.iterations).isEqualTo(300_000)
        assertThat(frame.verifier?.saltBase64)
            .isEqualTo(Base64.getEncoder().encodeToString(salt))
    }
}
