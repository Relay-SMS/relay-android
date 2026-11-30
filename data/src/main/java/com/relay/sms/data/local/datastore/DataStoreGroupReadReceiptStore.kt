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
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.groupReadReceiptDataStore by preferencesDataStore(name = "group_read_receipts")

/**
 * Round 69 — the [GroupReadReceiptStore] implementation: one
 * small Preferences DataStore file, same pattern as
 * [DataStorePresenceLastSeenStore] — no new storage mechanism,
 * no Room migration for a three-column map.
 *
 * Stored as one comma-joined string (`group.read`):
 * `conversationId|memberAddress=epochMs` triples, e.g.
 * `11|+33612345678=1800000000000,11|+33687654321=1800000001000`.
 * A single key keeps the read-modify-write inside one `edit`
 * block (atomic — DataStore serializes edits), and the file
 * stays tiny: the map is capped at [MAX_ENTRIES] triples,
 * dropping the oldest watermarks, so it cannot grow without
 * bound as groups accumulate. Member addresses are canonical
 * ([canonicalPhone]) at write time, so one member maps to one
 * key whatever form the carrier reported.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and
 * the `read_at` stamp already landed (the next receipt retries
 * the write).
 */
@Singleton
class DataStoreGroupReadReceiptStore @Inject constructor(
    @ApplicationContext context: Context,
) : GroupReadReceiptStore {

    private val dataStore: DataStore<Preferences> = context.groupReadReceiptDataStore

    override val flow: Flow<Map<Long, Map<String, Long>>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_READ]) }
        .catch { t ->
            Timber.w(t, "GroupReadReceiptStore: read failed, serving empty")
            emit(emptyMap())
        }

    override suspend fun record(conversationId: Long, memberAddress: String, readUpToMs: Long) {
        runCatching {
            dataStore.edit { prefs ->
                val updated = merged(
                    decode(prefs[KEY_READ]),
                    conversationId,
                    memberAddress.canonicalPhone(),
                    readUpToMs,
                )
                prefs[KEY_READ] = encode(updated)
            }
        }.onFailure { t ->
            Timber.w(t, "GroupReadReceiptStore: record failed")
        }
    }

    companion object {
        /**
         * How many (conversation, member) watermarks are kept.
         * Far above any realistic group-member count, and the
         * bound is what keeps the file tiny.
         */
        const val MAX_ENTRIES = 200

        private val KEY_READ = stringPreferencesKey("group.read")

        /**
         * Merges one receipt into [current]: the watermark for
         * ([conversationId], [memberAddress]) keeps the max, so
         * a delayed older receipt never rewinds it, and the
         * result is capped at [MAX_ENTRIES] triples, dropping
         * the oldest watermarks. Pure, so the merge is
         * unit-testable on plain JVM.
         */
        fun merged(
            current: Map<Long, Map<String, Long>>,
            conversationId: Long,
            memberAddress: String,
            readUpToMs: Long,
        ): Map<Long, Map<String, Long>> {
            val updated = current.mapValues { it.value.toMutableMap() }.toMutableMap()
            val members = updated.getOrPut(conversationId) { mutableMapOf() }
            members[memberAddress] = maxOf(members[memberAddress] ?: 0L, readUpToMs)
            val kept = updated.entries
                .flatMap { (conversation, byMember) ->
                    byMember.entries.map { (member, at) -> Triple(conversation, member, at) }
                }
                .sortedByDescending { it.third }
                .take(MAX_ENTRIES)
            return kept.groupBy({ it.first }, { it.second to it.third })
                .mapValues { it.value.toMap() }
        }

        /** Encodes [map] as comma-joined `conversationId|member=timestampMs` triples. */
        fun encode(map: Map<Long, Map<String, Long>>): String =
            map.entries.flatMap { (conversation, byMember) ->
                byMember.entries.map { (member, at) -> "$conversation|$member=$at" }
            }.joinToString(",")

        /**
         * Decodes the stored string back to a map. Malformed
         * triples (no `|` or `=`, a non-number conversation or
         * timestamp, a blank member) are dropped rather than
         * failing the whole read — a hand-edited or partially
         * written value must never wipe the rest.
         */
        fun decode(raw: String?): Map<Long, Map<String, Long>> {
            if (raw.isNullOrBlank()) return emptyMap()
            val result = mutableMapOf<Long, MutableMap<String, Long>>()
            for (triple in raw.split(",")) {
                val (conversationId, member, at) = parseTriple(triple) ?: continue
                result.getOrPut(conversationId) { mutableMapOf() }[member] = at
            }
            return result
        }

        /**
         * Parses one `conversationId|member=timestampMs` triple, or
         * null when malformed. Split out of [decode] so the loop
         * holds a single jump (Detekt LoopWithTooManyJumpStatements).
         */
        private fun parseTriple(triple: String): Triple<Long, String, Long>? {
            val bar = triple.indexOf('|')
            val eq = triple.lastIndexOf('=')
            if (bar <= 0 || eq <= bar + 1) return null
            val conversationId = triple.substring(0, bar).toLongOrNull()
            val member = triple.substring(bar + 1, eq)
            val at = triple.substring(eq + 1).toLongOrNull()
            return if (conversationId == null || member.isBlank() || at == null) {
                null
            } else {
                Triple(conversationId, member, at)
            }
        }
    }
}
