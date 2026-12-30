/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.sync.SyncProtocol
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.slot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 73 — the Encryption-settings sync glue: the
 * `encryption_settings` snapshot (read + live flow) and the
 * `set_encryption_setting` write-back. The harness lives in
 * RepositoryE2eSyncSourceHarness.
 */
class RepositoryE2eSyncSourceEncryptionSettingsTest {

    @Test fun `encryptionSettings maps the four toggles`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.settings.hydratedOrNull() } returns AppSettings(
            encryption = EncryptionSettings(
                autoDiscoverRelayContacts = true,
                typingIndicators = false,
                presenceIndicators = true,
                readReceipts = false,
                directExtras = false,
                smsFallbackExtras = true,
            ),
        )

        val settings = harness.source.encryptionSettings()

        assertThat(settings).isEqualTo(
            SyncProtocol.EncryptionSettings(
                autoDiscover = true,
                typingIndicators = false,
                presenceIndicators = true,
                readReceipts = false,
                directExtras = false,
                smsFallbackExtras = true,
            ),
        )
    }

    @Test fun `encryptionSettings is null when the settings are unreadable`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.settings.hydratedOrNull() } returns null

        assertThat(harness.source.encryptionSettings()).isNull()
    }

    @Test fun `observeEncryptionSettings maps the settings flow`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        every { harness.settings.flow } returns flowOf(
            AppSettings(
                encryption = EncryptionSettings(
                    autoDiscoverRelayContacts = true,
                    readReceipts = false,
                ),
            ),
        )

        val settings = harness.source.observeEncryptionSettings().first()

        assertThat(settings).isEqualTo(
            SyncProtocol.EncryptionSettings(
                autoDiscover = true,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = false,
            ),
        )
    }

    @Test fun `setEncryptionSetting turns auto-discovery on`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting("auto_discover_relay_contacts", true)

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.autoDiscoverRelayContacts).isTrue()
        // The other toggles are untouched (defaults: on, on, on).
        assertThat(updated.encryption.typingIndicators).isTrue()
        assertThat(updated.encryption.presenceIndicators).isTrue()
        assertThat(updated.encryption.readReceipts).isTrue()
    }

    @Test fun `setEncryptionSetting turns typing indicators off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting("typing_indicators", false)

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.typingIndicators).isFalse()
        assertThat(updated.encryption.autoDiscoverRelayContacts).isFalse()
        assertThat(updated.encryption.presenceIndicators).isTrue()
        assertThat(updated.encryption.readReceipts).isTrue()
    }

    @Test fun `setEncryptionSetting turns presence indicators off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting("presence_indicators", false)

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.presenceIndicators).isFalse()
        assertThat(updated.encryption.autoDiscoverRelayContacts).isFalse()
        assertThat(updated.encryption.typingIndicators).isTrue()
        assertThat(updated.encryption.readReceipts).isTrue()
    }

    @Test fun `setEncryptionSetting turns read receipts off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting("read_receipts", false)

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.readReceipts).isFalse()
        assertThat(updated.encryption.autoDiscoverRelayContacts).isFalse()
        assertThat(updated.encryption.typingIndicators).isTrue()
        assertThat(updated.encryption.presenceIndicators).isTrue()
    }

    @Test fun `setEncryptionSetting turns direct extras off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting("direct_extras", false)

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.directExtras).isFalse()
        assertThat(updated.encryption.smsFallbackExtras).isFalse()
    }

    @Test fun `setEncryptionSetting turns sms fallback extras on`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting(
            "sms_fallback_extras",
            true,
        )

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.smsFallbackExtras).isTrue()
        assertThat(updated.encryption.directExtras).isTrue()
    }

    @Test fun `setEncryptionSetting turns plaintext storage off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val transform = slot<(AppSettings) -> AppSettings>()
        coEvery { harness.settings.update(capture(transform)) } just Runs

        val result = harness.source.setEncryptionSetting(
            "plaintext_system_storage",
            false,
        )

        assertThat(result.ok).isTrue()
        val updated = transform.captured(AppSettings())
        assertThat(updated.encryption.plaintextSystemStorage).isFalse()
        assertThat(updated.encryption.directExtras).isTrue()
    }

    @Test fun `setEncryptionSetting refuses an unknown key`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()

        val result = harness.source.setEncryptionSetting("carrier_pigeon", true)

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.UNKNOWN_SETTING)
        // Nothing is written for an unknown key.
        coVerify(exactly = 0) { harness.settings.update(any()) }
    }
}
