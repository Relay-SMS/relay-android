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
        var previousHash: String? = null
        val canonical = peerAddress.canonicalPhone()
        runCatching {
            dataStore.edit { prefs ->
                val current = decode(prefs[KEY_PROFILES])
                previousHash = current[canonical]?.avatarHashHex
                val updated = merged(
                    current,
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
            // A winning NO-avatar profile is an explicit
            // removal: delete the old thumbnail at once. A
            // winning DIFFERENT avatar keeps the previous
            // thumbnail until the new chunks complete and
            // saveAvatar replaces it — deleting it when the
            // profile packet lands blanks a known face to
            // initials for the whole transfer/repair window
            // (Kristin, 2026-12-09). Repair still keys on the
            // exact new hash being absent, so keeping the old
            // file for display cannot stop the new one landing.
            if (won && avatarHashHex == null && previousHash != null) {
                deleteSupersededAvatars(canonical, keepHashHex = null)
            }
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
            // The hash-named file is verified, not trusted by
            // name: a corrupt/partial file (or one written by
            // a crashed save under the new name) otherwise
            // showed a broken/old face forever, and its mere
            // existence told the repair request nothing was
            // missing. Size-cap first, then hash; a mismatch
            // deletes the file and reads as missing, which is
            // what triggers the repair.
            val hashed = File(dir, "$canonical-$avatarHashHex.jpg")
            if (hashed.exists()) {
                return verifiedAvatarFile(hashed, avatarHashHex, deleteOnMismatch = true)
            }
            // Legacy fallback ONLY when the unhashed file's
            // bytes actually hash to the requested avatar.
            // Returning it unverified showed the OLD face
            // indefinitely after a change (and made the
            // missing-avatar repair think nothing was missing).
            val legacy = File(dir, "$canonical.jpg")
            return if (legacy.exists()) {
                verifiedAvatarFile(legacy, avatarHashHex, deleteOnMismatch = false)
            } else {
                null
            }
        }
        return File(dir, "$canonical.jpg").takeIf { it.exists() }
    }

    override fun displayAvatarFile(
        peerAddress: String,
        avatarHashHex: String?,
    ): File? = displayAvatarFileIn(
        dir = File(context.filesDir, AVATAR_DIR),
        canonical = peerAddress.canonicalPhone(),
        currentHashHex = avatarHashHex,
    )

    /** Whether [name] is a thumbnail file (any hash, or legacy) for [canonical]. */
    private fun isAvatarFileFor(name: String, canonical: String): Boolean =
        isAvatarFileNameFor(name, canonical)

    private suspend fun bumpAvatarVersion() {
        runCatching {
            dataStore.edit { prefs ->
                prefs[KEY_AVATAR_VERSION] = (prefs[KEY_AVATAR_VERSION] ?: 0L) + 1L
            }
        }
    }

    override suspend fun deleteAvatar(peerAddress: String) {
        runCatching {
            deleteSupersededAvatars(peerAddress.canonicalPhone(), keepHashHex = null)
        }.onFailure { t ->
            Timber.w(t, "PeerProfileStore: avatar delete failed")
        }
    }

    override suspend fun deleteProfile(peerAddress: String) {
        val canonical = peerAddress.canonicalPhone()
        runCatching {
            dataStore.edit { prefs ->
                prefs[KEY_PROFILES] = encode(without(decode(prefs[KEY_PROFILES]), canonical))
            }
            deleteSupersededAvatars(canonical, keepHashHex = null)
        }.onFailure { t ->
            Timber.w(t, "PeerProfileStore: profile delete failed")
        }
    }

    /** Deletes this peer's thumbnails except one stored under [keepHashHex]. */
    private suspend fun deleteSupersededAvatars(canonical: String, keepHashHex: String?) {
        val dir = File(context.filesDir, AVATAR_DIR)
        val keepName = keepHashHex?.let { "$canonical-$it.jpg" }
        var deleted = false
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName &&
                isAvatarFileFor(file.name, canonical) &&
                file.delete()
            ) {
                deleted = true
            }
        }
        if (deleted) bumpAvatarVersion()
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

        /** [current] without [peerAddress]'s record (canonicalised). Pure. */
        fun without(
            current: Map<String, PeerProfileStore.Record>,
            peerAddress: String,
        ): Map<String, PeerProfileStore.Record> =
            current - peerAddress.canonicalPhone()

        /**
         * [file] when its bytes actually hash to
         * [avatarHashHex] (size-capped before reading), else
         * null — deleting the file first when
         * [deleteOnMismatch], so a corrupt hash-named file
         * cannot keep posing as the current avatar. Pure
         * file IO, no store state.
         */
        fun verifiedAvatarFile(
            file: File,
            avatarHashHex: String,
            deleteOnMismatch: Boolean,
        ): File? {
            val matches = runCatching {
                file.length() in 1..MAX_AVATAR_BYTES.toLong() &&
                    avatarHashHex(file.readBytes()) == avatarHashHex
            }.getOrDefault(false)
            if (matches) return file
            if (deleteOnMismatch) runCatching { file.delete() }
            return null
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

        /** Whether [name] is a thumbnail file (any hash, or legacy) for [canonical]. Pure. */
        fun isAvatarFileNameFor(name: String, canonical: String): Boolean =
            name == "$canonical.jpg" ||
                (name.startsWith("$canonical-") && name.endsWith(".jpg"))

        /**
         * Display selection in [dir]: exact current thumbnail
         * when complete, else newest verified previous face
         * while [currentHashHex] is still arriving; null hash
         * (explicit removal) displays none. Pure file IO.
         */
        fun displayAvatarFileIn(
            dir: File,
            canonical: String,
            currentHashHex: String?,
        ): File? {
            val currentHash = currentHashHex ?: return null
            val exact = File(dir, "$canonical-$currentHash.jpg")
            val legacy = File(dir, "$canonical.jpg")
            val current = listOf(exact to true, legacy to false)
                .firstNotNullOfOrNull { (file, deleteOnMismatch) ->
                    if (file.exists()) {
                        verifiedAvatarFile(file, currentHash, deleteOnMismatch)
                    } else {
                        null
                    }
                }
            if (current != null) return current
            val previous = dir.listFiles()
                ?.filter { isAvatarFileNameFor(it.name, canonical) }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            for (file in previous) {
                val fileHash = file.name
                    .removePrefix("$canonical-")
                    .removeSuffix(".jpg")
                    .takeIf { it.length == 16 }
                val verified = if (fileHash != null) {
                    verifiedAvatarFile(file, fileHash, deleteOnMismatch = true)
                } else {
                    file.takeIf {
                        runCatching {
                            it.length() in 1..MAX_AVATAR_BYTES.toLong() &&
                                isValidAvatarBytes(it.readBytes())
                        }.getOrDefault(false)
                    }
                }
                if (verified != null) return verified
            }
            return null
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
