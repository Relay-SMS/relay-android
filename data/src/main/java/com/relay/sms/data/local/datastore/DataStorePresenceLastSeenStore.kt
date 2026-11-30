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
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.presenceLastSeenDataStore by preferencesDataStore(name = "presence_last_seen")

/**
 * Round 69 — the [PresenceLastSeenStore] implementation: one
 * small Preferences DataStore file, same pattern as
 * [RecentReactionsStore] — no new storage mechanism, no Room
 * migration for a two-column map.
 *
 * Stored as one comma-joined string (`presence.lastSeen`):
 * `conversationId=epochMs` pairs, e.g.
 * `12=1800000000000,34=1800000001000`. A single key keeps the
 * read-modify-write inside one `edit` block (atomic — DataStore
 * serializes edits), and the file stays tiny: the map is capped
 * at [MAX_ENTRIES], dropping the oldest timestamps, so it cannot
 * grow without bound as conversations accumulate.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and the
 * in-memory manager keeps the value for this session (the next
 * presence receipt retries the write).
 */
@Singleton
class DataStorePresenceLastSeenStore @Inject constructor(
    @ApplicationContext context: Context,
) : PresenceLastSeenStore {

    private val dataStore: DataStore<Preferences> = context.presenceLastSeenDataStore

    override val flow: Flow<Map<Long, Long>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_LAST_SEEN]) }
        .catch { t ->
            Timber.w(t, "PresenceLastSeenStore: read failed, serving empty")
            emit(emptyMap())
        }

    override suspend fun record(conversationId: Long, seenAtMs: Long) {
        runCatching {
            dataStore.edit { prefs ->
                val current = decode(prefs[KEY_LAST_SEEN])
                val updated = (current + (conversationId to seenAtMs))
                    .entries
                    .sortedByDescending { it.value }
                    .take(MAX_ENTRIES)
                    .associate { it.key to it.value }
                prefs[KEY_LAST_SEEN] = encode(updated)
            }
        }.onFailure { t ->
            Timber.w(t, "PresenceLastSeenStore: record failed")
        }
    }

    companion object {
        /**
         * How many conversations' timestamps are kept. Far above
         * any realistic Relay-contact count, and the bound is what
         * keeps the file tiny.
         */
        const val MAX_ENTRIES = 200

        private val KEY_LAST_SEEN = stringPreferencesKey("presence.lastSeen")

        /** Encodes [map] as comma-joined `id=timestampMs` pairs. */
        fun encode(map: Map<Long, Long>): String =
            map.entries.joinToString(",") { "${it.key}=${it.value}" }

        /**
         * Decodes the stored string back to a map. Malformed
         * pairs (no `=`, a non-number on either side) are dropped
         * rather than failing the whole read — a hand-edited or
         * partially written value must never wipe the rest.
         */
        fun decode(raw: String?): Map<Long, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            return raw.split(",")
                .mapNotNull { pair ->
                    val eq = pair.indexOf('=')
                    if (eq <= 0) return@mapNotNull null
                    val id = pair.substring(0, eq).toLongOrNull() ?: return@mapNotNull null
                    val at = pair.substring(eq + 1).toLongOrNull() ?: return@mapNotNull null
                    id to at
                }
                .toMap()
        }
    }
}
