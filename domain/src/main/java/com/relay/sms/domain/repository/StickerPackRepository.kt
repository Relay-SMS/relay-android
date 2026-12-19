/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.stickers.PendingStickerPackChanges
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.StickerPackUploadStatus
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
 * Tablet pack upload adds the reverse direction: locally
 * installed packs upload to the hub ([checkUploadedPack] /
 * [installUploadedPack] on the hub side), and rename / remove /
 * reorder on a linked device queue in
 * [pendingStickerPackChanges] until the hub confirms them.
 */
interface StickerPackRepository : StickerPackSyncRepository {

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
     * the listed ones. The order is also recorded as pending:
     * on a linked device it replays to the hub, whose snapshot
     * then carries it to every device; on the hub itself the
     * snapshot already carries it and the pending record is
     * never replayed.
     */
    suspend fun reorderPacks(orderedIds: List<String>)

    /**
     * Activates or deactivates one pack (Kristin 2026-12-12).
     * Free keeps at most 3 packs active: activating a fourth
     * answers false and changes nothing — deactivate one first
     * (the swap). Deactivating always works and never deletes
     * the pack. The choice is recorded as pending so a linked
     * device replays it to the hub, whose snapshot carries the
     * active set to every device including desktop.
     */
    suspend fun setPackActive(id: String, active: Boolean): Boolean

    /** The stored active pack ids, or null when none chosen yet. */
    suspend fun storedActivePackIds(): List<String>?

    /**
     * Applies the hub's active set from a snapshot (linked
     * device): becomes the local choice unless a local change
     * is still pending. Null (older hub) leaves it alone.
     */
    suspend fun applySyncedActivePackIds(ids: List<String>?)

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

        /** Custom-pack creation refused on Free (Pro only). */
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
        PACK_NOT_FOUND,
        PACK_TOO_LARGE,
        DOWNLOAD_FAILED,
        DECRYPT_FAILED,
        IO_ERROR,
    }

    /**
     * Installs an already-assembled pack (files + manifest model, as
     * produced by the zip / link / images importers). The creation
     * gate runs here, at the store, so every entry point is covered:
     * [StickerPackInstallSource.CUSTOM_CREATION] on Free answers
     * [InstallResult.GateRefused] and writes nothing, while Signal,
     * Telegram and received packs install on Free at any installed
     * count. Then dedup on the pack id, then the files and the Room
     * rows atomically. The caller supplies the sticker bytes keyed
     * by file name.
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
     * reference to the pack dir. Removing a PHONE pack on a
     * linked device records a pending removal (the tombstone):
     * the hub's next snapshot must not resurrect it before the
     * removal replays to the hub, after which the pack leaves
     * the phone and every linked device. Installing the same
     * pack locally clears the tombstone. Removing a locally
     * installed pack that never uploaded is local-only — the
     * hub never held it.
     */
    suspend fun removePack(id: String)

    /**
     * Renames a pack: the stored title (and the pack dir's
     * manifest) update in place; items and files are untouched.
     * A blank title is ignored. On the hub phone the new title
     * rides the next pack snapshot to linked devices like any
     * other pack metadata; renaming a PHONE pack on a linked
     * device records a pending rename that replays to the hub
     * (a snapshot in between keeps the local title). Renaming
     * a locally installed pack needs no queue entry: the new
     * title rides its upload announcement.
     */
    suspend fun renamePack(id: String, title: String)

    /**
     * Sticker Round B — merges the hub phone's full pack set
     * into this device's store (the linked-tablet mirror; the
     * desktop merge rules, same contract):
     * - a snapshot pack upserts as a PHONE pack, unless the
     *   user removed it on this device (pending removal — a
     *   local removal must not resurrect on the next snapshot
     *   before it replays to the hub; once the snapshot no
     *   longer lists it, the hub has confirmed and the
     *   tombstone clears);
     * - a local PHONE pack absent from the snapshot was
     *   removed on the phone: its rows and files leave too;
     * - a locally imported pack whose id the snapshot lists
     *   with identical sticker content (same files, same
     *   SHA-256s) is adopted as a PHONE pack — it is the same
     *   pack, already on the hub; a local title that differs
     *   becomes a pending rename instead of being overwritten;
     * - a locally imported pack whose id the snapshot lists
     *   with different content is a conflict: it stays
     *   local-only, untouched, and is recorded in
     *   [PendingStickerPackChanges.conflictedPackIds] so the
     *   sync layer never announces it;
     * - a pending local rename keeps its title over the
     *   snapshot's until the snapshot carries that title;
     * - [order] is the hub's display order: it becomes the
     *   local manual order unless a local reorder is pending
     *   (the pending order wins until the snapshot matches
     *   it). Local-only packs keep their relative place as
     *   far as the merge allows. An empty [order] from an
     *   older hub leaves the local order alone.
     *
     * Metadata lands first; the returned refs are the files
     * this device still needs (missing on disk, or present
     * with a different SHA-256 than the snapshot claims) for
     * the caller to request from the hub one by one. An
     * invalid snapshot entry (unsafe name, no stickers, a
     * non-sticker extension) is skipped, never stored.
     */
    suspend fun applyPhoneSyncedPacks(
        packs: List<SyncedStickerPack>,
        order: List<String> = emptyList(),
        activePackIds: List<String>? = null,
    ): List<StickerPackFileRef>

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

/**
 * The sync-facing half of [StickerPackRepository]: the durable
 * offline queue, upload confirmation/conflict records, and the
 * hub-side upload/write-back application. Split out so each
 * interface stays a readable contract; the one implementation
 * implements both through [StickerPackRepository].
 */
interface StickerPackSyncRepository {

    /** The durable offline queue of unconfirmed pack changes. */
    suspend fun pendingStickerPackChanges(): PendingStickerPackChanges

    /**
     * The offline queue as a flow: emits on every durable
     * change (a conflict recorded, prompted, or resolved;
     * a snapshot merge), so the conflict prompt and the
     * sync layer's reconcile never wait for a pack change.
     */
    fun observePendingStickerPackChanges(): Flow<PendingStickerPackChanges>

    /**
     * Records that the user was shown the one-time conflict
     * prompt for [id], so it never repeats on reconnect or
     * restart. The manage screen's entry point remains.
     */
    suspend fun markStickerPackConflictPrompted(id: String)

    /**
     * Applies the user's [resolution] for a conflicted pack.
     * KEEP_BOTH installs this device's copy under a fresh id
     * and a disambiguated title (it then uploads as a new
     * pack) and frees the original id for the phone's pack
     * to mirror down. KEEP_PHONE discards this device's copy
     * without a tombstone, so the phone's pack mirrors down
     * and is never removed from the hub. REPLACE_PHONE only
     * records the choice durably: the sync layer announces
     * the pack with an explicit replace flag on reconnect,
     * and the conflict clears when the hub confirms. A
     * no-op for a pack that is not conflicted. False when a
     * local execution could not complete (the conflict then
     * stands, untouched).
     */
    suspend fun resolveStickerPackConflict(
        id: String,
        resolution: StickerPackConflictResolution,
    ): Boolean

    /** Clears a pending removal (the hub confirmed it). */
    suspend fun clearPendingStickerPackRemoval(id: String)

    /**
     * Clears a pending rename, only when it still carries
     * [title] — a newer rename recorded while the hub's answer
     * was in flight must survive the older answer.
     */
    suspend fun clearPendingStickerPackRename(id: String, title: String)

    /**
     * Clears the pending order, only when it still equals
     * [order] — same newer-edit guard as the rename.
     */
    suspend fun clearPendingStickerPackOrder(order: List<String>)

    /**
     * Re-queues the current manual pack order as pending, if
     * one exists. A linked device calls this after a locally
     * installed pack finishes uploading to the hub: an
     * earlier reorder may have named the pack before the hub
     * held it (the hub drops unknown ids), so the full order
     * replays once the hub holds every named pack.
     */
    suspend fun requeueManualPackOrder() {}

    /**
     * The hub confirmed this device's upload of [id]: the pack
     * becomes a PHONE pack (the hub owns it now, like a pack
     * mirrored down) and any conflict record clears. A no-op
     * for an unknown pack.
     */
    suspend fun markPackSyncedFromHub(id: String)

    /** Records that the hub refused [id] as a content conflict. */
    suspend fun markPackSyncConflict(id: String)

    /**
     * One pack file's bytes, for a linked device answering the
     * hub's upload pull. Only a listed sticker file of an
     * installed pack is served; anything else answers null.
     */
    suspend fun readPackFile(packId: String, file: String): ByteArray?

    /**
     * Hub side of an upload announcement: how the announced
     * pack relates to this store (see
     * [StickerPackUploadStatus]). Validation is strict — safe
     * names, sticker extensions, a claimed size + SHA-256 per
     * sticker within the caps — because the announcement
     * decides what the hub will pull and install.
     */
    suspend fun checkUploadedPack(pack: SyncedStickerPack): StickerPackUploadStatus

    /**
     * As [checkUploadedPack], for an announcement carrying
     * the user's explicit replace choice: a same-id pack
     * with different content plans as ABSENT (pull and
     * overwrite) instead of CONFLICT. Without the flag the
     * hub never overwrites.
     */
    suspend fun checkUploadedPack(
        pack: SyncedStickerPack,
        replaceExisting: Boolean,
    ): StickerPackUploadStatus

    /**
     * Hub side: installs an announced pack from the pulled
     * [stickerBytes] (every sticker, keyed by file name; each
     * file's size + SHA-256 must match the announcement), or —
     * when the hub already holds the identical pack — refreshes
     * its metadata (title, author, cover, emoji order) from
     * the announcement with [stickerBytes] empty. A conflict
     * or a malformed announcement answers false and writes
     * nothing. Idempotent: installing the same pack twice
     * leaves one pack. The installed pack's source is
     * RECEIVED (it arrived from a linked device). No creation
     * gate applies here: the announcement carries no install
     * origin, and the pack was already created/imported on
     * the linked device under that device's gate — refusing
     * it on the hub would strand Signal/Telegram/received
     * packs and packs created while Pro was active.
     */
    suspend fun installUploadedPack(
        pack: SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
    ): Boolean

    /**
     * As [installUploadedPack], for an announcement carrying
     * the user's explicit replace choice: a same-id pack
     * with different content is overwritten by the pulled,
     * verified bytes. The new files are staged first, so a
     * failed write leaves the hub's pack untouched.
     */
    suspend fun installUploadedPack(
        pack: SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
        replaceExisting: Boolean,
    ): Boolean

    /**
     * Hub side: applies a linked device's rename directly,
     * without recording a pending rename on the hub. False
     * when no such pack (or a blank title).
     */
    suspend fun renamePackFromSync(id: String, title: String): Boolean

    /**
     * Hub side: applies a linked device's removal directly,
     * without a tombstone on the hub. True when the pack is
     * gone afterwards, including when it was already gone —
     * removal is idempotent.
     */
    suspend fun removePackFromSync(id: String): Boolean

    /**
     * Hub side: applies a linked device's pack order. Ids the
     * hub does not hold are dropped; packs the order does not
     * name keep their current relative order after the named
     * ones. Never records a pending order on the hub.
     */
    suspend fun reorderPacksFromSync(order: List<String>)

    /**
     * Hub side: applies a linked device's active pack set.
     * Ids the hub does not hold are dropped and the Free cap
     * is enforced here too. Never records a pending set.
     */
    suspend fun setActivePacksFromSync(ids: List<String>)
}
