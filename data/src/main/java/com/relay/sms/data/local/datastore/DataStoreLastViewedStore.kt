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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.lastViewedDataStore by preferencesDataStore(name = "last_viewed")

/**
 * Round 73 — the [LastViewedStore] implementation: one small
 * Preferences DataStore file, same pattern as
 * [DataStorePresenceLastSeenStore] — no new storage mechanism,
 * no Room migration for a two-column map.
 *
 * Stored as one comma-joined string (`lastViewed`):
 * `conversationId=epochMs` pairs, e.g.
 * `12=1800000000000,34=1800000001000`. A single key keeps the
 * read-modify-write inside one `edit` block (atomic — DataStore
 * serializes edits), and the file stays tiny: the map is capped
 * at [MAX_ENTRIES], dropping the oldest timestamps, so it cannot
 * grow without bound as conversations accumulate.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and
 * the next thread-open retries the write.
 */
@Singleton
class DataStoreLastViewedStore @Inject constructor(
    @ApplicationContext context: Context,
) : LastViewedStore {

    private val dataStore: DataStore<Preferences> = context.lastViewedDataStore

    override val flow: Flow<Map<Long, Long>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_LAST_VIEWED]) }
        .catch { t ->
            Timber.w(t, "LastViewedStore: read failed, serving empty")
            emit(emptyMap())
        }

    /**
     * Round 73 — the throwing one-shot read for the boot
     * answer: reads the DataStore directly, with NO catch —
     * a read failure throws so the caller reads "never
     * viewed" (and skips the frame) instead of an empty map
     * that would be indistinguishable from it. The live path
     * keeps using [flow] (fail-soft).
     */
    override suspend fun snapshot(): Map<Long, Long> =
        decode(dataStore.data.first()[KEY_LAST_VIEWED])

    override suspend fun record(conversationId: Long, viewedAtMs: Long) {
        runCatching {
            dataStore.edit { prefs ->
                val current = decode(prefs[KEY_LAST_VIEWED])
                prefs[KEY_LAST_VIEWED] = encode(capped(current + (conversationId to viewedAtMs)))
            }
        }.onFailure { t ->
            Timber.w(t, "LastViewedStore: record failed")
        }
    }

    /**
     * The [MAX_ENTRIES] cap, shared by [record]: the most
     * recently viewed conversations win, so the file stays
     * tiny no matter how the map got here.
     */
    private fun capped(map: Map<Long, Long>): Map<Long, Long> =
        map.entries
            .sortedByDescending { it.value }
            .take(MAX_ENTRIES)
            .associate { it.key to it.value }

    companion object {
        /**
         * How many conversations' timestamps are kept. Far above
         * any realistic Relay-contact count, and the bound is what
         * keeps the file tiny.
         */
        const val MAX_ENTRIES = 200

        private val KEY_LAST_VIEWED = stringPreferencesKey("lastViewed")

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
