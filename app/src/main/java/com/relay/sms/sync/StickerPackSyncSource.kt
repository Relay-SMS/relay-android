/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Sticker Round B — the seam between the sync engine and the
 * phone's custom sticker packs (SYNC_PROTOCOL.md, Sticker pack
 * sync). The sync package defines this contract and never sees
 * Room, the pack files, or the importer: the implementation
 * lives outside the sync package and maps the installed packs
 * to the wire DTOs.
 *
 * A separate interface from [SyncMessageSource] on purpose: the
 * pack store is a different subsystem (its own Room tables, its
 * own file dirs), and the engine's pack surface — the full-set
 * frame, the file pull both ways, and the rename / remove /
 * reorder write-backs — deserves its own seam, like notes
 * ([NoteSyncSource]) and E2E ([E2eSyncSource]). The phone is
 * the source of truth: a linked device merges the snapshot
 * into its local store and pulls the files it is missing, and
 * a pack installed on a linked device uploads here and
 * re-broadcasts in the snapshot like a phone-installed pack.
 */
interface StickerPackSyncSource {

    /**
     * Every installed custom pack, alphabetical by title — the
     * snapshot source for `sticker_packs`. Metadata only (each
     * sticker's size + SHA-256 included, so a receiver can tell
     * a missing or stale copy from a current one). A genuinely
     * empty set sends an empty list (the receiver clears its
     * phone packs); a failed read throws, so the caller skips
     * the frame instead of clearing the receiver's packs. A
     * sticker whose file no longer reads is left out of its
     * pack (and a pack left with no readable stickers is left
     * out entirely) — advertising a file the hub cannot serve
     * would make the receiver re-request it on every snapshot.
     */
    suspend fun stickerPacks(): SyncProtocol.StickerPacks

    /**
     * The live version of [stickerPacks]: re-emits whenever a
     * pack is installed or removed on the phone, so a
     * phone-side change re-sends the full set.
     */
    fun observeStickerPacks(): Flow<SyncProtocol.StickerPacks>

    /**
     * Opens one pack file's bytes for a
     * `sticker_pack_file_request`. The membership guard is the
     * pack's own item list: [file] must be one of [packId]'s
     * stickers (an unsafe name is simply not one) — a linked
     * device can only pull files the snapshot advertised.
     * [AttachmentOpenResult.Unknown] for no such pack / not a
     * sticker of it, [AttachmentOpenResult.Unreadable] when the
     * row exists but the bytes don't. The caller closes the
     * stream.
     */
    suspend fun openStickerPackFile(packId: String, file: String): AttachmentOpenResult

    /**
     * Tablet pack upload — how an announced pack relates to
     * the hub's store, before any file bytes move:
     * [UploadPlan.AlreadyPresent] (identical content held;
     * the announcement's metadata is applied),
     * [UploadPlan.Conflict] (the id is held with different
     * content — never overwritten), [UploadPlan.Invalid]
     * (malformed announcement), or [UploadPlan.PullFiles]
     * (a new pack: the engine requests every sticker file).
     * The default refuses, so a source without upload support
     * (tests) never half-installs a pack.
     */
    suspend fun planStickerPackUpload(pack: SyncProtocol.SyncedStickerPack): UploadPlan =
        UploadPlan.Invalid

    /**
     * As [planStickerPackUpload], for an announcement
     * carrying the user's explicit replace choice: a
     * same-id pack with different content plans
     * [UploadPlan.PullFiles] (pull and overwrite) instead
     * of [UploadPlan.Conflict]. The default keeps the
     * no-overwrite plan, so a source without replace
     * support never overwrites.
     */
    suspend fun planStickerPackUpload(
        pack: SyncProtocol.SyncedStickerPack,
        replaceExisting: Boolean,
    ): UploadPlan = planStickerPackUpload(pack)

    /**
     * Tablet pack upload — installs a pulled pack from its
     * verified [stickerBytes] (every sticker, keyed by file
     * name). The engine verified each file's size + SHA-256
     * against the announcement; the store re-verifies before
     * writing. False when the pack cannot land (a conflict
     * raced in, a write failed).
     */
    suspend fun installUploadedStickerPack(
        pack: SyncProtocol.SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
    ): Boolean = false

    /**
     * As [installUploadedStickerPack], for an announcement
     * carrying the user's explicit replace choice: the
     * pulled, verified bytes overwrite the hub's same-id
     * pack. The default refuses the overwrite (delegates
     * to the no-replace install).
     */
    suspend fun installUploadedStickerPack(
        pack: SyncProtocol.SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
        replaceExisting: Boolean,
    ): Boolean = installUploadedStickerPack(pack, stickerBytes)

    /**
     * Tablet pack upload — a linked device's rename, applied
     * on the hub. False when no such pack. The snapshot
     * collector re-broadcasts the new title to every session.
     */
    suspend fun renameStickerPack(packId: String, title: String): Boolean = false

    /**
     * Tablet pack upload — a linked device's removal, applied
     * on the hub. Idempotent: true when the pack is gone
     * afterwards, including when it was already gone.
     */
    suspend fun removeStickerPack(packId: String): Boolean = false

    /**
     * Tablet pack upload — a linked device's pack order,
     * applied on the hub (unknown ids dropped, unnamed packs
     * keep their relative order after the named ones).
     */
    suspend fun reorderStickerPacks(
        order: List<String>,
        builtinAfterPackId: String? = null,
    ): Boolean = false

    /**
     * A linked device's active pack set, applied on the hub
     * (unknown ids dropped, Free cap enforced).
     */
    suspend fun setActiveStickerPacks(ids: List<String>): Boolean = false

    /**
     * Sticker recents sync — the hub's Recently used sticker
     * row with its write marker, the snapshot source for
     * `sticker_recents`. The default is an empty pre-sync row
     * (tests without a recents store).
     */
    suspend fun stickerRecents(): SyncProtocol.StickerRecents =
        SyncProtocol.StickerRecents()

    /** Live [stickerRecents]: re-emits on any phone-side record/clear. */
    fun observeStickerRecents(): Flow<SyncProtocol.StickerRecents> =
        flowOf(SyncProtocol.StickerRecents())

    /**
     * A linked device's recents write-back, applied on the hub
     * only when its marker is newer than the hub's (the phone
     * wins a tie). False when stale/refused.
     */
    suspend fun applyStickerRecents(value: SyncProtocol.SetStickerRecents): Boolean =
        false

    /** The hub's decision on one upload announcement. */
    sealed interface UploadPlan {
        /** A new pack: pull every sticker file, then install. */
        data object PullFiles : UploadPlan

        /** Identical content already held; metadata applied. */
        data object AlreadyPresent : UploadPlan

        /** The id is held with different sticker content. */
        data object Conflict : UploadPlan

        /** The announcement is malformed. */
        data object Invalid : UploadPlan
    }
}
