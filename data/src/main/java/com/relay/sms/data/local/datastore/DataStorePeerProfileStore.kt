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
import com.relay.sms.core.ext.canonicalPhone
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

private val Context.peerProfileDataStore by preferencesDataStore(name = "peer_profiles")

/**
 * Round 74 — the [PeerProfileStore] implementation: one small
 * Preferences DataStore file, same pattern as
 * [DataStoreGroupNameStore] — no new storage mechanism, no
 * Room migration for a per-peer map.
 *
 * Stored as one comma-joined string (`peer.profiles`):
 * `canonical|updatedAtMs|avatarHashHex|base64url(displayName)`
 * quadruples. The name rides base64url (no padding) because a
 * name may contain any of the separators (`,`, `|`, `=`); the
 * address, timestamp, and hash never do. An empty base64
 * segment means a cleared name; an empty hash segment means
 * no avatar. A single key keeps the read-modify-write inside
 * one `edit` block (atomic — DataStore serializes edits), and
 * the map is capped at [MAX_ENTRIES] records, dropping the
 * oldest profiles, so it cannot grow without bound.
 *
 * Avatar thumbnails live beside it in filesDir
 * (`peer_avatars/<canonical>.jpg`): a thumbnail is written
 * only after its bytes pass [com.relay.sms.e2e
 * .ProfileAvatarCodec.isValidImageBytes], and a no-avatar
 * profile deletes the previous thumbnail, so a stale file is
 * never shown for a peer who removed their avatar.
 *
 * Fail-soft both ways, like the other small stores: a read
 * failure serves an empty map, a write failure is logged and
 * returns `false` / null.
 */
@Singleton
class DataStorePeerProfileStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : PeerProfileStore {

    private val dataStore: DataStore<Preferences> = context.peerProfileDataStore

    override val flow: Flow<Map<String, PeerProfileStore.Record>> = dataStore.data
        .map { prefs -> decode(prefs[KEY_PROFILES]) }
        .catch { t ->
            Timber.w(t, "PeerProfileStore: read failed, serving empty")
            emit(emptyMap())
        }

    override val avatarVersion: Flow<Long> = dataStore.data
        .map { prefs -> prefs[KEY_AVATAR_VERSION] ?: 0L }
        .catch { t ->
            Timber.w(t, "PeerProfileStore: avatar version read failed")
            emit(0L)
        }

    override suspend fun applyIfNewer(
        peerAddress: String,
        displayName: String?,
        updatedAtMs: Long,
        avatarHashHex: String?,
    ): Boolean {
        var won = false
        val canonical = peerAddress.canonicalPhone()
        runCatching {
            dataStore.edit { prefs ->
                val updated = merged(
                    decode(prefs[KEY_PROFILES]),
                    canonical,
                    displayName,
                    updatedAtMs,
                    avatarHashHex,
                )
                val record = updated[canonical]
                won = record?.updatedAtMs == updatedAtMs &&
                    record.displayName == displayName &&
                    record.avatarHashHex == avatarHashHex
                prefs[KEY_PROFILES] = encode(updated)
            }
            // A no-avatar profile that won deletes the previous
            // thumbnail, so the old face never shows for a peer
            // who removed their avatar.
            if (won && avatarHashHex == null) deleteAvatar(canonical)
        }.onFailure { t ->
            Timber.w(t, "PeerProfileStore: record failed")
            won = false
        }
        return won
    }

    override suspend fun saveAvatar(peerAddress: String, bytes: ByteArray): File? {
        // Validation lives in the codec (magic bytes + size cap);
        // the store only writes bytes that already passed it.
        // The check is re-run here so a caller that skips the
        // codec cannot land an arbitrary file in filesDir.
        if (!isValidAvatarBytes(bytes)) return null
        val canonical = peerAddress.canonicalPhone()
        return runCatching {
            val dir = File(context.filesDir, AVATAR_DIR).apply { mkdirs() }
            // Hash-named + atomic: a stale thumbnail can never
            // be mistaken for the current one, readers never
            // see a half-written file, and the URI changes
            // with the image (no stale image-cache entry).
            val file = File(dir, "$canonical-${avatarHashHex(bytes)}.jpg")
            val tmp = File(dir, "$canonical.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                file.writeBytes(bytes)
            }
            // Superseded thumbnails (older hashes + the legacy
            // unhashed name) go, so only the current face can
            // ever resolve.
            dir.listFiles()?.forEach { other ->
                if (other != file && isAvatarFileFor(other.name, canonical)) {
                    other.delete()
                }
            }
            bumpAvatarVersion()
            file
        }.onFailure { t ->
            Timber.w(t, "PeerProfileStore: avatar write failed")
        }.getOrNull()
    }

    override fun avatarFile(peerAddress: String): File? =
        avatarFile(peerAddress, null)

    override fun avatarFile(peerAddress: String, avatarHashHex: String?): File? {
        val canonical = peerAddress.canonicalPhone()
        val dir = File(context.filesDir, AVATAR_DIR)
        if (avatarHashHex != null) {
            val hashed = File(dir, "$canonical-$avatarHashHex.jpg")
            if (hashed.exists()) return hashed
            // Legacy fallback: thumbnails stored before
            // hash-naming. The next save replaces it; until
            // then showing it beats showing nothing.
        }
        return File(dir, "$canonical.jpg").takeIf { it.exists() }
    }

    /** Whether [name] is a thumbnail file (any hash, or legacy) for [canonical]. */
    private fun isAvatarFileFor(name: String, canonical: String): Boolean =
        name == "$canonical.jpg" ||
            (name.startsWith("$canonical-") && name.endsWith(".jpg"))

    private suspend fun bumpAvatarVersion() {
        runCatching {
            dataStore.edit { prefs ->
                prefs[KEY_AVATAR_VERSION] = (prefs[KEY_AVATAR_VERSION] ?: 0L) + 1L
            }
        }
    }

    override suspend fun deleteAvatar(peerAddress: String) {
        runCatching {
            val canonical = peerAddress.canonicalPhone()
            val dir = File(context.filesDir, AVATAR_DIR)
            var deleted = false
            dir.listFiles()?.forEach { file ->
                if (isAvatarFileFor(file.name, canonical) && file.delete()) {
                    deleted = true
                }
            }
            if (deleted) bumpAvatarVersion()
        }.onFailure { t ->
            Timber.w(t, "PeerProfileStore: avatar delete failed")
        }
    }

    companion object {
        /** How many peer profiles are kept. Far above any realistic peer count. */
        const val MAX_ENTRIES = 200

        /** Subdirectory of filesDir holding peer avatar thumbnails. */
        const val AVATAR_DIR = "peer_avatars"

        private val KEY_PROFILES = stringPreferencesKey("peer.profiles")
        private val KEY_AVATAR_VERSION = longPreferencesKey("peer.avatar.version")

        /**
         * Whether [incoming] wins last-writer-wins against
         * [existing]: later timestamp wins, and on an equal
         * timestamp the lexicographically greater avatar hash
         * wins (null sorts below any hash — a no-avatar profile
         * at the same instant loses to an avatar profile, so
         * the two converge instead of flapping). Pure, so the
         * merge is unit-testable on plain JVM.
         */
        fun wins(
            existing: PeerProfileStore.Record,
            incoming: PeerProfileStore.Record,
        ): Boolean = when {
            incoming.updatedAtMs != existing.updatedAtMs ->
                incoming.updatedAtMs > existing.updatedAtMs
            else -> (incoming.avatarHashHex ?: "") > (existing.avatarHashHex ?: "")
        }

        /** Merges one profile into [current], capped at [MAX_ENTRIES]. Pure. */
        fun merged(
            current: Map<String, PeerProfileStore.Record>,
            peerAddress: String,
            displayName: String?,
            updatedAtMs: Long,
            avatarHashHex: String?,
        ): Map<String, PeerProfileStore.Record> {
            val canonical = peerAddress.canonicalPhone()
            val updated = current.toMutableMap()
            val existing = updated[canonical]
            val incoming = PeerProfileStore.Record(displayName, updatedAtMs, avatarHashHex)
            if (existing == null || wins(existing, incoming)) {
                updated[canonical] = incoming
            }
            val kept = updated.entries
                .sortedByDescending { it.value.updatedAtMs }
                .take(MAX_ENTRIES)
            return kept.associate { it.key to it.value }
        }

        /** Encodes the map as the stored comma-joined string. Pure. */
        fun encode(map: Map<String, PeerProfileStore.Record>): String =
            map.entries.joinToString(",") { (address, record) ->
                val nameB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (record.displayName ?: "").toByteArray(Charsets.UTF_8),
                )
                "$address|${record.updatedAtMs}|${record.avatarHashHex ?: ""}|$nameB64"
            }

        /** Decodes the stored string; a malformed entry is skipped, never fatal. Pure. */
        fun decode(raw: String?): Map<String, PeerProfileStore.Record> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = mutableMapOf<String, PeerProfileStore.Record>()
            for (entry in raw.split(",")) {
                val parsed = parseEntry(entry) ?: continue
                out[parsed.first] = parsed.second
            }
            return out
        }

        /** Parses one `address|updatedAt|hash|nameB64` entry, or null when malformed. Pure. */
        private fun parseEntry(entry: String): Pair<String, PeerProfileStore.Record>? {
            val parts = entry.split("|")
            if (parts.size != 4 || parts[0].isBlank()) return null
            val updatedAt = parts[1].toLongOrNull() ?: return null
            val nameBytes = runCatching {
                Base64.getUrlDecoder().decode(parts[3])
            }.getOrNull() ?: return null
            // An empty segment is a CLEARED name (null), not a
            // malformed entry — only undecodable base64 skips.
            val name = String(nameBytes, Charsets.UTF_8).takeIf { it.isNotEmpty() }
            return parts[0] to PeerProfileStore.Record(
                displayName = name,
                updatedAtMs = updatedAt,
                avatarHashHex = parts[2].takeIf { it.isNotEmpty() },
            )
        }

        /**
         * The avatar-byte gate, duplicated small here so the
         * data module does not depend on the app module's codec:
         * a JPEG (FFD8), PNG, or WebP magic, and at most
         * [MAX_AVATAR_BYTES] bytes. The codec
         * ([com.relay.sms.e2e.ProfileAvatarCodec]) is the
         * authority; this is the same check, kept in sync by
         * the shared [MAX_AVATAR_BYTES] value and the
         * [ProfileAvatarCodecTest] / store tests.
         */
        const val MAX_AVATAR_BYTES: Int = 8 * 1024

        /** First 8 bytes of the SHA-256 of [bytes], 16 lowercase hex chars. Pure. */
        fun avatarHashHex(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun isValidAvatarBytes(bytes: ByteArray): Boolean {
            if (bytes.isEmpty() || bytes.size > MAX_AVATAR_BYTES) return false
            val isJpeg = bytes.size >= 3 &&
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            val isPng = bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            val isWebP = bytes.size >= 12 &&
                bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
                bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
            return isJpeg || isPng || isWebP
        }
    }
}
