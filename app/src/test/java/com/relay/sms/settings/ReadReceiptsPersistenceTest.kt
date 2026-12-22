/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.testing.magasinDeTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Read receipts toggle on disk (Kristin 2026-12-22: the
 * toggle would not move — `readReceipts` was never written
 * or read back in SettingsRepository, so every write
 * re-emitted the default ON). Default ON when absent; an
 * explicit OFF survives the write/read round trip, and the
 * typing/presence toggles stay independent of it.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class ReadReceiptsPersistenceTest {

    @get:Rule
    val dossier = TemporaryFolder()

    private val porteeMagasin = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val magasin by lazy { magasinDeTest(dossier, porteeMagasin) }

    @After
    fun fermeLeMagasin() {
        porteeMagasin.cancel()
    }

    @Test
    fun readReceiptsDefaultOnWhenKeyAbsent() {
        runBlocking {
            val portee = CoroutineScope(Dispatchers.Unconfined)
            try {
                val encryption =
                    SettingsRepository(magasin, portee).flow.first().encryption
                assertThat(encryption.readReceipts).isTrue()
            } finally {
                portee.cancel()
            }
        }
    }

    @Test
    fun readReceiptsOffSurvivesWriteAndReadIndependently() {
        runBlocking {
            val portee = CoroutineScope(Dispatchers.Unconfined)
            try {
                val depot = SettingsRepository(magasin, portee)
                depot.update {
                    it.copy(
                        encryption = it.encryption.copy(
                            readReceipts = false,
                            typingIndicators = false,
                            presenceIndicators = true,
                        ),
                    )
                }

                assertThat(magasin.data.first()[READ_RECEIPTS]).isFalse()
                val encryption =
                    SettingsRepository(magasin, portee).flow.first().encryption
                assertThat(encryption.readReceipts).isFalse()
                assertThat(encryption.typingIndicators).isFalse()
                assertThat(encryption.presenceIndicators).isTrue()
            } finally {
                portee.cancel()
            }
        }
    }

    private companion object {
        /** The key as written on disk. */
        val READ_RECEIPTS = booleanPreferencesKey("e2e.readReceipts")
    }
}
