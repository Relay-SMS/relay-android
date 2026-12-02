/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackInstallSource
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
 * No pack sync to linked devices in v1.
 */
interface StickerPackRepository {

    /** Every installed pack, newest first, with its items. */
    fun observeAll(): Flow<List<StickerPack>>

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
        STICKER_TOO_LARGE,
        NOT_TRANSPARENT,
        BAD_DIMENSIONS,
        UNSUPPORTED_FORMAT,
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
     * reference to the pack dir.
     */
    suspend fun removePack(id: String)

    /**
     * Builds the shareable `.zip` for a pack (Relay manifest +
     * sticker files) as bytes, for the OS share sheet. Export is
     * never gated.
     */
    suspend fun exportPackZip(id: String): ByteArray?
}
