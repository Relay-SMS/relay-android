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
 * Message effects (Settings → Appearance) on disk: ON by
 * default — an absent `appearance.messageEffects` key (every
 * existing install) reads as on — and an explicit OFF survives the
 * write/read round trip. Local-only: nothing here syncs.
 *
 * JUnit 4 via the vintage engine: block bodies, never
 * `fun f() = runBlocking {…}` (see [TextScalePersistenceTest]).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class MessageEffectsPersistenceTest {

    @get:Rule
    val dossier = TemporaryFolder()

    private val porteeMagasin = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val magasin by lazy { magasinDeTest(dossier, porteeMagasin) }

    @After
    fun fermeLeMagasin() {
        porteeMagasin.cancel()
    }

    @Test
    fun messageEffectsDefaultOnWhenKeyAbsent() {
        runBlocking {
            val portee = CoroutineScope(Dispatchers.Unconfined)
            try {
                assertThat(SettingsRepository(magasin, portee).flow.first().appearance.messageEffects)
                    .isTrue()
            } finally {
                portee.cancel()
            }
        }
    }

    @Test
    fun messageEffectsOffSurvivesWriteAndRead() {
        runBlocking {
            val portee = CoroutineScope(Dispatchers.Unconfined)
            try {
                val depot = SettingsRepository(magasin, portee)
                depot.update { it.copy(appearance = it.appearance.copy(messageEffects = false)) }

                assertThat(magasin.data.first()[MESSAGE_EFFECTS]).isFalse()
                assertThat(SettingsRepository(magasin, portee).flow.first().appearance.messageEffects)
                    .isFalse()
            } finally {
                portee.cancel()
            }
        }
    }

    private companion object {
        /** The key as written on disk. */
        val MESSAGE_EFFECTS = booleanPreferencesKey("appearance.messageEffects")
    }
}
