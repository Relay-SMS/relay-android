/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.stickers

/**
 * Round A (mobile only) — a custom sticker pack.
 *
 * The built-in "Relay" pack (the 38 Twemoji in
 * [com.relay.sms.ui.components.STICKER_EMOJIS]) is NOT a
 * [StickerPack]: it stays a hardcoded list, has no Room row, no 3-dot menu
 * and cannot be removed. Every pack here is a user-installed pack: IMPORTED
 * (from a zip, a signal.art link, or loose images), RECEIVED (a pack shared
 * to this phone — same storage, different install source for the gate) or
 * BUILTIN (reserved; no built-in pack is stored as a row in v1).
 *
 * Pack files live in `filesDir/sticker_packs/<id>/` (sticker files +
 * `manifest.json`); this model carries only metadata — the UI resolves a
 * sticker's file through [com.relay.sms.data.stickers.StickerPackFiles].
 * No pack sync to linked devices in v1: packs are per-device imports.
 */
data class StickerPack(
    /** Random UUID at import; stable per device, the dedup key. */
    val id: String,
    /** Required; blank titles are rejected at import. */
    val title: String,
    /** Optional. */
    val author: String?,
    /** File name of the cover sticker inside the pack dir. */
    val coverFile: String,
    val source: StickerPackSource,
    /** Epoch millis of the install. */
    val createdAt: Long,
    /** Number of stickers in the pack. */
    val stickerCount: Int,
    /** The stickers, in pack order. Empty when only metadata was loaded. */
    val items: List<StickerPackItem> = emptyList(),
)

/** One sticker inside a [StickerPack]. */
data class StickerPackItem(
    /** File name inside the pack dir, e.g. `0.webp`. Never a path. */
    val file: String,
    /** The single emoji mapped to this sticker. */
    val emoji: String,
    /** Position in the pack, 0-based. */
    val sortOrder: Int,
)

/** Where a stored pack came from. */
enum class StickerPackSource {
    BUILTIN,
    IMPORTED,
    RECEIVED,
}

/**
 * Round A — which install path a pack arrived through. The gate applies
 * ONLY to [SELF_IMPORT] (the plus icon); installing a [RECEIVED_PACK]
 * is never gated, even after a trial ends.
 */
enum class StickerPackInstallSource {
    SELF_IMPORT,
    RECEIVED_PACK,
}

/**
 * Round A — the install gate hook. ONLY the plus-icon install flow
 * consults this; sharing, sending from an installed pack, receiving a
 * friend's pack and the built-in pack are never gated.
 *
 * The v1 implementation always returns `true` — no licence
 * infrastructure is built now. When the Pro tier ships, the real
 * implementation answers from the entitlement store, and NOTHING else
 * changes: trial end / Pro lapse never revokes installed packs, only
 * the ability to install NEW packs via the plus icon.
 */
interface StickerPackGate {
    /** True when the user may install a new pack via the plus icon. */
    fun canAddStickerPack(): Boolean
}
