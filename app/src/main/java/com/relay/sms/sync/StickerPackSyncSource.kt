/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.flow.Flow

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
 * own file dirs), and the engine's pack surface — one full-set
 * frame plus one file request — deserves its own seam, like
 * notes ([NoteSyncSource]) and E2E ([E2eSyncSource]). The phone
 * is the source of truth: a linked device merges the snapshot
 * into its local store and pulls the files it is missing;
 * nothing a linked device installs uploads back in this round.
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
}
