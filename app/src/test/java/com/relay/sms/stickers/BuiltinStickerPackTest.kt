/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The built-in Relay Mix pack (Kristin 2026-12-14): visible
 * while installed, replaced (not duplicated) by a real file
 * pack of the same title, and counting toward the Free
 * 3-pack limit only while visible — removing it frees a slot.
 */
class BuiltinStickerPackTest {

    @Test
    fun `installed by default state shows the built-in section`() {
        assertThat(builtinRelayMixVisible(true, emptyList())).isTrue()
        assertThat(builtinRelayMixVisible(true, listOf("Cats"))).isTrue()
    }

    @Test
    fun `removed built-in pack is hidden`() {
        assertThat(builtinRelayMixVisible(false, emptyList())).isFalse()
        assertThat(builtinRelayMixVisible(false, listOf("Cats"))).isFalse()
    }

    @Test
    fun `a file pack titled Relay Mix replaces the built-in section`() {
        assertThat(builtinRelayMixVisible(true, listOf("Relay Mix"))).isFalse()
        assertThat(builtinRelayMixVisible(true, listOf("relay mix"))).isFalse()
        assertThat(builtinRelayMixVisible(true, listOf("Relay Mix 2"))).isTrue()
    }

    @Test
    fun `visible built-in pack counts toward the free limit`() {
        assertThat(stickerPackCountForLimit(0, builtinVisible = true)).isEqualTo(1)
        assertThat(stickerPackCountForLimit(2, builtinVisible = true)).isEqualTo(3)
        assertThat(stickerPackCountForLimit(3, builtinVisible = true)).isEqualTo(4)
    }

    @Test
    fun `removing the built-in pack frees a free slot`() {
        assertThat(stickerPackCountForLimit(3, builtinVisible = false)).isEqualTo(3)
        assertThat(stickerPackCountForLimit(0, builtinVisible = false)).isEqualTo(0)
    }

    @Test
    fun `synthetic row slots in alphabetically`() {
        assertThat(relayMixInsertIndex(emptyList())).isEqualTo(0)
        assertThat(relayMixInsertIndex(listOf("Cats", "Zebra"))).isEqualTo(1)
        assertThat(relayMixInsertIndex(listOf("apple", "banana"))).isEqualTo(2)
        assertThat(relayMixInsertIndex(listOf("Zebra"))).isEqualTo(0)
    }

    @Test
    fun `dragged Relay Mix keeps its spot`() {
        val ids = listOf("c", "a", "b")
        val titles = listOf("Cats", "Alpha", "Beta")
        // Never reordered: alphabetical slot.
        assertThat(relayMixInsertIndex(ids, titles, null)).isEqualTo(3)
        // Dragged to the top.
        assertThat(relayMixInsertIndex(ids, titles, "")).isEqualTo(0)
        // Dragged below Alpha.
        assertThat(relayMixInsertIndex(ids, titles, "a")).isEqualTo(2)
        // Anchor pack removed: alphabetical fallback.
        assertThat(relayMixInsertIndex(ids, titles, "gone")).isEqualTo(3)
    }
}
