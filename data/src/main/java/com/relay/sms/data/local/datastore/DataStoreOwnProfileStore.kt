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
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.ownProfileDataStore by preferencesDataStore(name = "own_profile")

/**
 * Round 74 — the [OwnProfileStore] implementation: one small
 * Preferences DataStore file, same pattern as
 * [DataStoreGroupNameStore] — no new storage mechanism, no
 * Room migration for three fields.
 *
 * Three keys (`profile.display_name`, `profile.updated_at_ms`,
 * `profile.avatar_hash_hex`); a missing name reads as null,
 * a missing timestamp as 0, a missing hash as null. One
 * `edit` block per write (atomic — DataStore serializes
 * edits). Fail-soft both ways, like the other small stores:
 * a read failure serves [OwnProfileStore.OwnProfile.EMPTY],
 * a write failure is logged and the previous profile is
 * returned.
 */
@Singleton
class DataStoreOwnProfileStore @Inject constructor(
    @ApplicationContext context: Context,
) : OwnProfileStore {

    private val dataStore: DataStore<Preferences> = context.ownProfileDataStore

    override val flow: Flow<OwnProfileStore.OwnProfile> = dataStore.data
        .map { prefs ->
            OwnProfileStore.OwnProfile(
                displayName = prefs[KEY_DISPLAY_NAME]?.takeIf { it.isNotEmpty() },
                updatedAtMs = prefs[KEY_UPDATED_AT_MS] ?: 0L,
                avatarHashHex = prefs[KEY_AVATAR_HASH]?.takeIf { it.isNotEmpty() },
            )
        }
        .catch { t ->
            Timber.w(t, "OwnProfileStore: read failed, serving empty")
            emit(OwnProfileStore.OwnProfile.EMPTY)
        }

    override suspend fun setDisplayName(name: String?, updatedAtMs: Long): OwnProfileStore.OwnProfile {
        var stored = OwnProfileStore.OwnProfile.EMPTY
        runCatching {
            dataStore.edit { prefs ->
                if (name.isNullOrBlank()) {
                    prefs.remove(KEY_DISPLAY_NAME)
                } else {
                    prefs[KEY_DISPLAY_NAME] = name.trim()
                }
                prefs[KEY_UPDATED_AT_MS] = updatedAtMs
                stored = OwnProfileStore.OwnProfile(
                    displayName = prefs[KEY_DISPLAY_NAME]?.takeIf { it.isNotEmpty() },
                    updatedAtMs = updatedAtMs,
                    avatarHashHex = prefs[KEY_AVATAR_HASH]?.takeIf { it.isNotEmpty() },
                )
            }
        }.onFailure { t ->
            Timber.w(t, "OwnProfileStore: display-name write failed")
        }
        return stored
    }

    override suspend fun setAvatarHash(avatarHashHex: String?, updatedAtMs: Long): OwnProfileStore.OwnProfile {
        var stored = OwnProfileStore.OwnProfile.EMPTY
        runCatching {
            dataStore.edit { prefs ->
                if (avatarHashHex.isNullOrBlank()) {
                    prefs.remove(KEY_AVATAR_HASH)
                } else {
                    prefs[KEY_AVATAR_HASH] = avatarHashHex.lowercase()
                }
                prefs[KEY_UPDATED_AT_MS] = updatedAtMs
                stored = OwnProfileStore.OwnProfile(
                    displayName = prefs[KEY_DISPLAY_NAME]?.takeIf { it.isNotEmpty() },
                    updatedAtMs = updatedAtMs,
                    avatarHashHex = prefs[KEY_AVATAR_HASH]?.takeIf { it.isNotEmpty() },
                )
            }
        }.onFailure { t ->
            Timber.w(t, "OwnProfileStore: avatar-hash write failed")
        }
        return stored
    }

    companion object {
        private val KEY_DISPLAY_NAME = stringPreferencesKey("profile.display_name")
        private val KEY_UPDATED_AT_MS = longPreferencesKey("profile.updated_at_ms")
        private val KEY_AVATAR_HASH = stringPreferencesKey("profile.avatar_hash_hex")
    }
}
