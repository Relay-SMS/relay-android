/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Recently used picker rows (Kristin 2026-12-13): prepend/dedupe/cap
 * and the sticker storage encoding. The row itself is Compose UI;
 * this locks the list behaviour it renders.
 */
class PickerRecentsTest {

    @Test
    fun `caps are emoji 24, sticker 16, gif 12`() {
        assertThat(MAX_RECENT_EMOJIS).isEqualTo(24)
        assertThat(MAX_RECENT_STICKERS).isEqualTo(16)
        assertThat(MAX_RECENT_GIFS).isEqualTo(12)
    }

    @Test
    fun `new item goes first, existing moves to front without duplicating`() {
        assertThat(prependRecent(listOf("😀", "❤️"), "🔥", MAX_RECENT_EMOJIS) { it })
            .containsExactly("🔥", "😀", "❤️").inOrder()
        assertThat(prependRecent(listOf("😀", "❤️", "🔥"), "🔥", MAX_RECENT_EMOJIS) { it })
            .containsExactly("🔥", "😀", "❤️").inOrder()
    }

    @Test
    fun `list is capped, oldest drops off`() {
        val list = (0 until MAX_RECENT_GIFS).map { "slug-$it" }
        val next = prependRecent(list, "slug-new", MAX_RECENT_GIFS) { it }
        assertThat(next).hasSize(MAX_RECENT_GIFS)
        assertThat(next.first()).isEqualTo("slug-new")
        assertThat(next).doesNotContain("slug-${MAX_RECENT_GIFS - 1}")
    }

    @Test
    fun `sticker encoding round-trips built-in and custom`() {
        // Built-in Relay Mix recents key by sticker file: every
        // sticker maps to the same emoji.
        val builtin = StickerRecent(packId = null, file = "12.webp", emoji = "😀")
        val otherBuiltin = StickerRecent(packId = null, file = "13.webp", emoji = "😀")
        val custom = StickerRecent(packId = "pack-1", file = "a.webp", emoji = "😀")
        assertThat(decodeStickerRecent(encodeStickerRecent(builtin))).isEqualTo(builtin)
        assertThat(decodeStickerRecent(encodeStickerRecent(custom))).isEqualTo(custom)
        assertThat(builtin.key).isNotEqualTo(otherBuiltin.key)
        assertThat(builtin.key).isNotEqualTo(custom.key)
    }

    @Test
    fun `old emoji-only built-in recents are dropped`() {
        // The pre-96-pack shape: no file, the Twemoji emoji alone.
        assertThat(decodeStickerRecent("\t\t🔥")).isNull()
        assertThat(
            StickerRecent(packId = null, file = null, emoji = "🔥").isCurrentShape,
        ).isFalse()
        assertThat(isBuiltinRelayMixFile("1.webp")).isTrue()
        assertThat(isBuiltinRelayMixFile("96.webp")).isTrue()
        assertThat(isBuiltinRelayMixFile("97.webp")).isFalse()
        assertThat(isBuiltinRelayMixFile("0.webp")).isFalse()
        assertThat(isBuiltinRelayMixFile("../1.webp")).isFalse()
    }

    @Test
    fun `malformed sticker lines decode to null`() {
        assertThat(decodeStickerRecent("")).isNull()
        assertThat(decodeStickerRecent("pack-1\t\t😀")).isNull()
        assertThat(decodeStickerRecent("\t\t")).isNull()
    }
}
