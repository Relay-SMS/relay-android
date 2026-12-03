/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackSource
import org.junit.jupiter.api.Test

/**
 * Manual pack order (Kristin 2026-12-03): drag-reorder overrides
 * alphabetical; unlisted packs (new installs) follow alphabetically.
 */
class StickerPackOrderTest {

    private fun pack(id: String, title: String) = StickerPack(
        id = id,
        title = title,
        author = null,
        coverFile = "0.webp",
        source = StickerPackSource.IMPORTED,
        createdAt = 0L,
        stickerCount = 1,
    )

    private val packs = listOf(
        pack("kitty", "Kitty"),
        pack("mario", "Super Mario Bros. 8-bit"),
        pack("custom", "Custom"),
    )

    @Test
    fun `no manual order is alphabetical`() {
        assertThat(sortPacks(packs, emptyList()).map { it.id })
            .containsExactly("custom", "kitty", "mario").inOrder()
    }

    @Test
    fun `manual order wins over alphabetical`() {
        assertThat(sortPacks(packs, listOf("mario", "kitty", "custom")).map { it.id })
            .containsExactly("mario", "kitty", "custom").inOrder()
    }

    @Test
    fun `unlisted packs follow alphabetically and stale ids are ignored`() {
        assertThat(sortPacks(packs, listOf("gone", "mario")).map { it.id })
            .containsExactly("mario", "custom", "kitty").inOrder()
    }
}
