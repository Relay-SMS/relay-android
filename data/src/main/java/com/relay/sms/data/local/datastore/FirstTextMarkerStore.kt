/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.relay.sms.core.ext.canonicalPhone
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.firstTextMarkerDataStore by preferencesDataStore(
    name = "first_text_markers",
)

/**
 * The peers this install has already sent its first-text marker to
 * (see `FirstTextMarker` in `:domain`): one marked text per person
 * per install, never repeated, so the claimed canonical addresses
 * persist here. Its own small DataStore file, like
 * [ViewerChoiceStore] — this is send-path state, not a user-facing
 * setting. A reinstall starts empty, which is exactly the design:
 * the first text after install carries the marker again.
 *
 * The primary constructor takes the [DataStore] so each JVM test
 * gets its own file; the `@Inject` constructor takes the
 * application `Context` like every other store.
 */
@Singleton
class FirstTextMarkerStore(
    private val dataStore: DataStore<Preferences>,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(context.firstTextMarkerDataStore)

    /**
     * Atomically claims [address]: `true` only for the first claim
     * ever (check-and-add inside one edit, so two concurrent first
     * sends cannot both mark). A store failure answers `false` —
     * the text goes out unmarked rather than risking a repeat.
     */
    suspend fun claim(address: String): Boolean {
        val key = address.canonicalPhone()
        var claimed = false
        runCatching {
            dataStore.edit { prefs ->
                val claimedSoFar = prefs[KEY_CLAIMED].orEmpty()
                if (key !in claimedSoFar) {
                    prefs[KEY_CLAIMED] = claimedSoFar + key
                    claimed = true
                }
            }
        }.onFailure { t ->
            Timber.w(t, "FirstTextMarkerStore: claim failed, sending unmarked")
            claimed = false
        }
        return claimed
    }

    /** Gives back [address]'s claim (its marked send never dispatched). */
    suspend fun release(address: String) {
        val key = address.canonicalPhone()
        runCatching {
            dataStore.edit { prefs ->
                prefs[KEY_CLAIMED] = prefs[KEY_CLAIMED].orEmpty() - key
            }
        }.onFailure { t ->
            Timber.w(t, "FirstTextMarkerStore: release failed")
        }
    }

    /** Whether [address] has already been claimed (diagnostics/tests). */
    suspend fun isClaimed(address: String): Boolean =
        runCatching {
            address.canonicalPhone() in dataStore.data.first()[KEY_CLAIMED].orEmpty()
        }.getOrDefault(false)

    companion object {
        private val KEY_CLAIMED = stringSetPreferencesKey("marker.claimed")
    }
}
