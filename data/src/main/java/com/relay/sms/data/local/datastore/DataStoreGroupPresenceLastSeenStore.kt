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
import com.relay.sms.core.ext.canonicalPhone
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.groupPresenceLastSeenDataStore by
    preferencesDataStore(name = "group_presence_last_seen")

/**
 * The [GroupPresenceLastSeenStore] implementation: one small
 * Preferences DataStore file, same pattern as
 * [DataStorePresenceLastSeenStore] and
 * [DataStoreGroupReadReceiptStore] — no new storage
 * mechanism, no Room migration for a three-column map.
 *
 * Stored as one comma-joined string (`presence.groupLastSeen`):
 * `conversationId|memberAddress=epochMs` triples, e.g.
 * `11|+33612345678=1800000000000,11|+33687654321=1800000001000`.
 * A single key keeps the read-modify-write inside one `edit`
 * block (atomic — DataStore serializes edits), and the file
 * stays tiny: the map is capped at [MAX_ENTRIES] triples,
 * dropping the oldest timestamps, so it cannot grow without
 * bound as groups accumulate. Member addresses are canonical
 * ([canonicalPhone]) at write time, so one member maps to one
 * key whatever form the carrier reported.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and
 * the in-memory manager keeps the value for this session (the
 * next presence receipt retries the write).
 */
@Singleton
class DataStoreGroupPresenceLastSeenStore @Inject constructor(
    @ApplicationContext context: Context,
) : GroupPresenceLastSeenStore {

    private val dataStore: DataStore<Preferences> = context.groupPresenceLastSeenDataStore

    override val flow: Flow<Map<Pair<Long, String>, Long>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_GROUP_LAST_SEEN]) }
        .catch { t ->
            Timber.w(t, "GroupPresenceLastSeenStore: read failed, serving empty")
            emit(emptyMap())
        }

    /**
     * The throwing one-shot read for the presence backfill:
     * reads the DataStore directly, with NO catch — a read
     * failure throws so the caller skips the snapshot frame
     * instead of sending an empty snapshot that would wrongly
     * clear the receiver's map. The live path keeps using
     * [flow] (fail-soft).
     */
    override suspend fun snapshot(): Map<Pair<Long, String>, Long> =
        decode(dataStore.data.first()[KEY_GROUP_LAST_SEEN])

    override suspend fun record(conversationId: Long, memberAddress: String, seenAtMs: Long) {
        runCatching {
            dataStore.edit { prefs ->
                val current = decode(prefs[KEY_GROUP_LAST_SEEN])
                val key = conversationId to memberAddress.canonicalPhone()
                prefs[KEY_GROUP_LAST_SEEN] = encode(capped(current + (key to seenAtMs)))
            }
        }.onFailure { t ->
            Timber.w(t, "GroupPresenceLastSeenStore: record failed")
        }
    }

    override suspend fun replaceAll(entries: Map<Pair<Long, String>, Long>) {
        runCatching {
            dataStore.edit { prefs ->
                val canonical = entries.mapKeys { (key, _) ->
                    key.first to key.second.canonicalPhone()
                }
                prefs[KEY_GROUP_LAST_SEEN] = encode(capped(canonical))
            }
        }.onFailure { t ->
            Timber.w(t, "GroupPresenceLastSeenStore: replaceAll failed")
        }
    }

    companion object {
        /**
         * How many (conversation, member) timestamps are kept.
         * Far above any realistic group-member count, and the
         * bound is what keeps the file tiny.
         */
        const val MAX_ENTRIES = 200

        private val KEY_GROUP_LAST_SEEN = stringPreferencesKey("presence.groupLastSeen")

        /**
         * The [MAX_ENTRIES] cap, shared by [record] and
         * [replaceAll]: the most recently seen members win, so
         * the file stays tiny no matter how the map got here.
         * Pure, so the cap is unit-testable on plain JVM.
         */
        fun capped(
            map: Map<Pair<Long, String>, Long>,
        ): Map<Pair<Long, String>, Long> =
            map.entries
                .sortedByDescending { it.value }
                .take(MAX_ENTRIES)
                .associate { it.key to it.value }

        /** Encodes [map] as comma-joined `conversationId|member=timestampMs` triples. */
        fun encode(map: Map<Pair<Long, String>, Long>): String =
            map.entries.joinToString(",") { "${it.key.first}|${it.key.second}=${it.value}" }

        /**
         * Decodes the stored string back to a map. Malformed
         * triples (no `|` or `=`, a non-number conversation or
         * timestamp, a blank member) are dropped rather than
         * failing the whole read — a hand-edited or partially
         * written value must never wipe the rest.
         */
        fun decode(raw: String?): Map<Pair<Long, String>, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            return raw.split(",")
                .mapNotNull { parseTriple(it) }
                .toMap()
        }

        /**
         * Parses one `conversationId|member=timestampMs` triple, or
         * null when malformed. Split out of [decode] so the loop
         * holds a single jump (Detekt LoopWithTooManyJumpStatements).
         */
        private fun parseTriple(triple: String): Pair<Pair<Long, String>, Long>? {
            val bar = triple.indexOf('|')
            val eq = triple.lastIndexOf('=')
            if (bar <= 0 || eq <= bar + 1) return null
            val conversationId = triple.substring(0, bar).toLongOrNull()
            val member = triple.substring(bar + 1, eq)
            val at = triple.substring(eq + 1).toLongOrNull()
            return if (conversationId == null || member.isBlank() || at == null) {
                null
            } else {
                (conversationId to member) to at
            }
        }
    }
}
