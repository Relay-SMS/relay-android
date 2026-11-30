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
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

private val Context.groupNameDataStore by preferencesDataStore(name = "group_names")

/**
 * Round 71 — the [GroupNameStore] implementation: one small
 * Preferences DataStore file, same pattern as
 * [DataStoreGroupReadReceiptStore] — no new storage mechanism,
 * no Room migration for a three-column map.
 *
 * Stored as one comma-joined string (`group.names`):
 * `groupIdHex|updatedAtMs|senderCanonical|base64url(name)`
 * quadruples, e.g.
 * `0123…|1800000000000|+33612345678=RmFtaWx5` (a cleared name
 * stores an empty base64 segment — clearing is a real update
 * with its own timestamp, not the absence of one). The name
 * rides base64url (no padding) because a name may contain any
 * of the separators (`,`, `|`, `=`); the group id, timestamp,
 * and sender never do. A single key keeps the read-modify-write
 * inside one `edit` block (atomic — DataStore serializes
 * edits), and the file stays tiny: the map is capped at
 * [MAX_ENTRIES] records, dropping the oldest renames, so it
 * cannot grow without bound as groups accumulate. Sender
 * addresses are canonical ([canonicalPhone]) at write time, so
 * one member maps to one key whatever form the carrier
 * reported.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and
 * returns `false` (the caller skips the conversation-row
 * write; the next rename retries it).
 */
@Singleton
class DataStoreGroupNameStore @Inject constructor(
    @ApplicationContext context: Context,
) : GroupNameStore {

    private val dataStore: DataStore<Preferences> = context.groupNameDataStore

    override val flow: Flow<Map<String, GroupNameStore.Record>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_NAMES]) }
        .catch { t ->
            Timber.w(t, "GroupNameStore: read failed, serving empty")
            emit(emptyMap())
        }

    override suspend fun applyIfNewer(
        groupIdHex: String,
        name: String?,
        updatedAtMs: Long,
        senderAddress: String,
    ): Boolean {
        var won = false
        runCatching {
            dataStore.edit { prefs ->
                val updated = merged(
                    decode(prefs[KEY_NAMES]),
                    groupIdHex,
                    name,
                    updatedAtMs,
                    senderAddress,
                )
                val record = updated[groupIdHex]
                won = record?.name == name && record?.updatedAtMs == updatedAtMs
                prefs[KEY_NAMES] = encode(updated)
            }
        }.onFailure { t ->
            Timber.w(t, "GroupNameStore: record failed")
            won = false
        }
        return won
    }

    companion object {
        /**
         * How many group-name records are kept. Far above any
         * realistic group count, and the bound is what keeps
         * the file tiny.
         */
        const val MAX_ENTRIES = 200

        private val KEY_NAMES = stringPreferencesKey("group.names")

        /**
         * Merges one rename into [current]: the incoming record
         * replaces the stored one only when it wins
         * last-writer-wins — later timestamp wins, and on an
         * equal timestamp the lexicographically greater sender
         * address wins — and the result is capped at
         * [MAX_ENTRIES] records, dropping the oldest renames.
         * Pure, so the merge is unit-testable on plain JVM.
         */
        fun merged(
            current: Map<String, GroupNameStore.Record>,
            groupIdHex: String,
            name: String?,
            updatedAtMs: Long,
            senderAddress: String,
        ): Map<String, GroupNameStore.Record> {
            val sender = senderAddress.canonicalPhone()
            val updated = current.toMutableMap()
            val existing = updated[groupIdHex]
            val incoming = GroupNameStore.Record(name, updatedAtMs, sender)
            if (existing == null || wins(existing, incoming)) {
                updated[groupIdHex] = incoming
            }
            val kept = updated.entries
                .sortedByDescending { it.value.updatedAtMs }
                .take(MAX_ENTRIES)
            return kept.associate { it.key to it.value }
        }

        /**
         * Whether [incoming] wins last-writer-wins against
         * [existing]: later timestamp wins, and on an equal
         * timestamp the lexicographically greater sender
         * address wins, so every member converges on the same
         * name whatever order the packets arrived in.
         */
        fun wins(existing: GroupNameStore.Record, incoming: GroupNameStore.Record): Boolean {
            if (incoming.updatedAtMs != existing.updatedAtMs) {
                return incoming.updatedAtMs > existing.updatedAtMs
            }
            return incoming.senderAddress > existing.senderAddress
        }

        /** Encodes [map] as comma-joined `groupId|at|sender|base64url(name)` quadruples. */
        fun encode(map: Map<String, GroupNameStore.Record>): String =
            map.entries.joinToString(",") { (groupId, record) ->
                val nameBytes = record.name.orEmpty().toByteArray(Charsets.UTF_8)
                val encodedName = Base64.getUrlEncoder().withoutPadding().encodeToString(nameBytes)
                "$groupId|${record.updatedAtMs}|${record.senderAddress}|$encodedName"
            }

        /**
         * Decodes the stored string back to a map. Malformed
         * quadruples (not four `|` parts, a non-number
         * timestamp, a blank group id or sender, undecodable
         * base64) are dropped rather than failing the whole
         * read — a hand-edited or partially written value must
         * never wipe the rest.
         */
        fun decode(raw: String?): Map<String, GroupNameStore.Record> {
            if (raw.isNullOrBlank()) return emptyMap()
            val result = mutableMapOf<String, GroupNameStore.Record>()
            for (quadruple in raw.split(",")) {
                val (groupId, record) = parseQuadruple(quadruple) ?: continue
                result[groupId] = record
            }
            return result
        }

        /**
         * Parses one `groupId|at|sender|base64url(name)`
         * quadruple, or null when malformed. Split out of
         * [decode] so the loop holds a single jump (Detekt
         * LoopWithTooManyJumpStatements).
         */
        private fun parseQuadruple(quadruple: String): Pair<String, GroupNameStore.Record>? {
            val parts = quadruple.split("|")
            if (parts.size != 4) return null
            val groupId = parts[0]
            val at = parts[1].toLongOrNull()
            val sender = parts[2]
            if (groupId.isBlank() || sender.isBlank() || at == null) return null
            val nameBytes = runCatching { Base64.getUrlDecoder().decode(parts[3]) }.getOrNull()
                ?: return null
            val name = String(nameBytes, Charsets.UTF_8).takeIf { it.isNotEmpty() }
            return groupId to GroupNameStore.Record(name, at, sender)
        }
    }
}
