/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.content.Context
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackAccessPolicy
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * The chosen active pack ids (Kristin 2026-12-12), one id per
 * line in `sticker_packs/active-packs.txt` beside the pack
 * dirs — the manual order's plain-text shape, no Room
 * migration. A missing file means no choice yet (the first 3
 * packs in display order are active on Free); an empty file is
 * a real choice (all deactivated). Extracted from the
 * repository so each class stays a readable size.
 */
internal class StickerPackActiveStore(private val packsDir: () -> File) {

    val activeIds = MutableStateFlow<List<String>?>(null)
    private var loaded = false

    private fun activeFile(): File = File(packsDir(), ACTIVE_PACKS_FILE_NAME)

    /** The stored choice; null when none was made yet. */
    fun read(): List<String>? =
        if (activeFile().exists()) readIdList(activeFile()) else null

    fun write(ids: List<String>) {
        runCatching {
            activeFile().parentFile?.mkdirs()
            activeFile().writeText(
                ids.joinToString("\n", postfix = if (ids.isEmpty()) "" else "\n"),
            )
        }
        loaded = true
        activeIds.value = ids
    }

    /** Annotates [sorted] packs with their active flag. */
    fun annotate(
        sorted: List<StickerPack>,
        storedActive: List<String>?,
        isPro: Boolean,
    ): List<StickerPack> {
        val stored = if (loaded) {
            storedActive
        } else {
            read().also {
                loaded = true
                activeIds.value = it
            }
        }
        val active = StickerPackAccessPolicy
            .activeIds(sorted.map { it.id }, stored, isPro)
            .toSet()
        return sorted.map { it.copy(active = it.id in active) }
    }

    /**
     * The updated active set for toggling [id], or null when
     * activating would exceed the Free cap (refuse, change
     * nothing — deactivate one first: the swap).
     */
    fun toggled(
        packIdsInOrder: List<String>,
        id: String,
        active: Boolean,
        isPro: Boolean,
    ): List<String>? {
        val current = StickerPackAccessPolicy
            .activeIds(packIdsInOrder, read(), isPro)
        return when {
            !active -> current - id
            id in current -> current
            StickerPackAccessPolicy.canActivate(current.size, isPro) ->
                current + id
            else -> null
        }
    }
}

internal const val ACTIVE_PACKS_FILE_NAME = "active-packs.txt"

/**
 * The Signal pack key and the Telegram set name live in the
 * pack dir's `manifest.json` (no Room column): packs installed
 * from a link carry their source there so they can be sent on
 * as that link. Read best-effort — a missing or unreadable
 * manifest just means "send as a file", and a malformed set
 * name is dropped, never surfaced.
 */
internal fun withStoredPackLinkSources(context: Context, pack: StickerPack): StickerPack {
    if (pack.signalPackKey != null &&
        pack.telegramSetName != null &&
        pack.relayCatalogSlug != null
    ) {
        return pack
    }
    val manifest = runCatching {
        parseRelayManifest(StickerPackFiles.manifestFile(context, pack.id).readBytes())
    }.getOrNull() ?: return pack
    return pack.copy(
        signalPackKey = pack.signalPackKey
            ?: manifest.signalPackKey?.takeIf { it.isNotBlank() },
        telegramSetName = validTelegramSetName(pack.telegramSetName)
            ?: validTelegramSetName(manifest.telegramSetName),
        relayCatalogSlug = validRelayCatalogSlug(pack.relayCatalogSlug)
            ?: validRelayCatalogSlug(manifest.relayCatalogSlug),
    )
}
