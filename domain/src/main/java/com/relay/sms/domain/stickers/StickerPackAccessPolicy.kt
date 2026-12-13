/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.stickers

import com.relay.sms.domain.licensing.FREE_STICKER_PACK_LIMIT

/**
 * Sticker-pack access (Kristin 2026-12-12): GIFs and stickers
 * are usable on Free; at most [FREE_STICKER_PACK_LIMIT] sticker
 * packs are ACTIVE at once, custom uploads counting toward the
 * limit. Other packs stay installed and visible, dimmed with a
 * PRO pill and inaccessible — never deleted. A Free user swaps
 * which packs are active by deactivating one and activating
 * another. Pro: every pack is active. The built-in Relay pack
 * is not a stored pack and never counts.
 */
object StickerPackAccessPolicy {

    /**
     * The active ids among [packIdsInOrder]. Pro: all. Free with
     * a stored choice: that choice, intersected with installed
     * packs and capped at the limit. Free with no stored choice
     * yet: the first packs in display order, up to the limit —
     * so an existing library keeps working and the rest dim.
     */
    fun activeIds(
        packIdsInOrder: List<String>,
        storedActiveIds: List<String>?,
        isPro: Boolean,
    ): List<String> {
        if (isPro) return packIdsInOrder
        val chosen = storedActiveIds
            ?.filter { it in packIdsInOrder }
            ?.distinct()
            ?: packIdsInOrder
        return chosen.take(FREE_STICKER_PACK_LIMIT)
    }

    /**
     * True when the too-many-packs overlay covers the sticker
     * drawer (Kristin 2026-12-13): Free with more than
     * [FREE_STICKER_PACK_LIMIT] packs installed. No toggles or
     * swaps — remove packs down to the limit, or upgrade.
     */
    fun exceedsFreePackLimit(installedCount: Int, isPro: Boolean): Boolean =
        !isPro && installedCount > FREE_STICKER_PACK_LIMIT

    /** True when one more pack may become active. */
    fun canActivate(activeCount: Int, isPro: Boolean): Boolean =
        isPro || activeCount < FREE_STICKER_PACK_LIMIT
}
