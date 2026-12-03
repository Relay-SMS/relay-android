/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import kotlinx.coroutines.flow.Flow

/**
 * Round A (mobile only) — the single write path for custom sticker packs.
 *
 * Storage is two Room tables (`sticker_packs` + `sticker_pack_items`,
 * schema v38) plus the pack files in `filesDir/sticker_packs/<id>/`.
 * All writes go through here — never call the DAO from the UI layer
 * directly (the dedup check, the file-dir write and the Room insert
 * must land together, and removal must delete rows AND files).
 *
 * Sticker Round B adds the linked-device mirror
 * ([applyPhoneSyncedPacks] / [storeSyncedStickerFile]): the hub
 * phone's pack set merges into the same store as PHONE packs.
 */
interface StickerPackRepository {

    /**
     * Every installed pack with its items, in the user's manual
     * order when they have reordered packs (Kristin 2026-12-03:
     * drag-reorder overrides alphabetical); packs not in the
     * manual order (new installs) follow, alphabetical by title
     * (case-insensitive).
     */
    fun observeAll(): Flow<List<StickerPack>>

    /**
     * Persists the manual pack order (pack ids, first first).
     * Ids that are not installed are ignored on read; installed
     * packs missing from the list keep alphabetical order after
     * the listed ones.
     */
    suspend fun reorderPacks(orderedIds: List<String>)

    /** One-shot snapshot of every installed pack id, for dedup. */
    suspend fun installedPackIds(): List<String>

    /** One pack with its items, or null. */
    suspend fun findById(id: String): StickerPack?

    /**
     * The outcome of an install attempt. [AlreadyInstalled] carries the
     * existing pack so the UI can offer to view it instead of failing.
     */
    sealed interface InstallResult {
        data class Installed(val pack: StickerPack) : InstallResult
        data class AlreadyInstalled(val pack: StickerPack) : InstallResult
        data class Rejected(val reason: InstallRejection) : InstallResult

        /** The gate refused a [StickerPackInstallSource.SELF_IMPORT]. */
        data object GateRefused : InstallResult
    }

    /** Why an install was refused (shown to the user, not a crash). */
    enum class InstallRejection {
        EMPTY_PACK,
        TOO_MANY_STICKERS,
        INVALID_MANIFEST,
        NO_VALID_STICKER,
        NOT_TRANSPARENT,
        UNSUPPORTED_FORMAT,
        UNSUPPORTED_WEBM,
        DOWNLOAD_FAILED,
        DECRYPT_FAILED,
        IO_ERROR,
    }

    /**
     * Installs an already-assembled pack (files + manifest model, as
     * produced by the zip / link / images importers). Applies the gate
     * for [StickerPackInstallSource.SELF_IMPORT] only, dedups on the
     * pack id, then writes the files and the Room rows atomically.
     * The caller supplies the sticker bytes keyed by file name.
     */
    suspend fun installAssembledPack(
        pack: StickerPack,
        stickerBytes: Map<String, ByteArray>,
        source: StickerPackInstallSource,
    ): InstallResult

    /**
     * Removes a pack: deletes the Room rows and the whole
     * `filesDir/sticker_packs/<id>/` dir. Already-sent stickers are
     * unaffected — a sent sticker is a copy in the MMS store, never a
     * reference to the pack dir. Sticker Round B — removing a
     * PHONE pack on a linked device is local-only: a tombstone
     * keeps the hub's next snapshot from resurrecting it (the
     * pack stays on the phone; installing the same pack locally
     * clears the tombstone).
     */
    suspend fun removePack(id: String)

    /**
     * Renames a pack: the stored title (and the pack dir's
     * manifest) update in place; items and files are untouched.
     * A blank title is ignored. On the hub phone the new title
     * rides the next pack snapshot to linked devices like any
     * other pack metadata; renaming a PHONE pack on a linked
     * device is local until the hub's next snapshot overwrites
     * it with the hub's title.
     */
    suspend fun renamePack(id: String, title: String)

    /**
     * Sticker Round B — merges the hub phone's full pack set
     * into this device's store (the linked-tablet mirror; the
     * desktop merge rules, same contract):
     * - a snapshot pack upserts as a PHONE pack, unless the
     *   user removed it on this device (tombstone — a local
     *   removal must not resurrect on the next snapshot);
     * - a local PHONE pack absent from the snapshot was
     *   removed on the phone: its rows and files leave too;
     * - a locally imported pack is never touched, even on an
     *   id collision (the same pack imported on both sides
     *   stays the local copy).
     *
     * Metadata lands first; the returned refs are the files
     * this device still needs (missing on disk, or present
     * with a different SHA-256 than the snapshot claims) for
     * the caller to request from the hub one by one. An
     * invalid snapshot entry (unsafe name, no stickers, a
     * non-sticker extension) is skipped, never stored.
     */
    suspend fun applyPhoneSyncedPacks(packs: List<SyncedStickerPack>): List<StickerPackFileRef>

    /**
     * Sticker Round B — stores one fetched pack file's bytes
     * (the answer to a file request the mirror made). Only a
     * PHONE pack's own sticker file is accepted — anything
     * else (unknown pack, a locally imported pack, a file the
     * pack does not list, an unsafe name) answers false and
     * writes nothing. The caller verifies size + SHA-256
     * before calling; this only writes.
     */
    suspend fun storeSyncedStickerFile(packId: String, file: String, bytes: ByteArray): Boolean

    /**
     * Builds the shareable `.zip` for a pack (Relay manifest +
     * sticker files) as bytes, for the OS share sheet. Export is
     * never gated.
     */
    suspend fun exportPackZip(id: String): ByteArray?
}
