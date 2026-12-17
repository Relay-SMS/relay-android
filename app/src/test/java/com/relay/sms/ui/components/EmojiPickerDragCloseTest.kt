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
 * Round A — the drag-to-close threshold ([shouldCloseOnDragEnd]):
 * a release below half the midway height closes the panel; anything
 * at or above it snaps back to a resting height. The gesture itself
 * (pointer input → height → [EmojiPickerPanel.endDrag]) is Compose
 * UI and needs a UI test; this file locks the decision it ends in.
 */
class EmojiPickerDragCloseTest {

    @Test
    fun `a release at zero height closes`() {
        assertThat(shouldCloseOnDragEnd(0f, 400f)).isTrue()
    }

    @Test
    fun `a release below half the midway height closes`() {
        assertThat(shouldCloseOnDragEnd(199f, 400f)).isTrue()
    }

    @Test
    fun `a release at exactly half the midway height does not close`() {
        assertThat(shouldCloseOnDragEnd(200f, 400f)).isFalse()
    }

    @Test
    fun `a release above half the midway height does not close`() {
        assertThat(shouldCloseOnDragEnd(350f, 400f)).isFalse()
    }

    @Test
    fun `a release at full height does not close`() {
        assertThat(shouldCloseOnDragEnd(800f, 400f)).isFalse()
    }

    @Test
    fun `pack limit overlay rests compact and caps at full height`() {
        // Kristin's compact mockup: around 400dp, never the old
        // full-height open on a tall screen; shorter screens cap
        // at full height and the overlay column scrolls.
        assertThat(stickerPackLimitHeightPx(900f, 400f)).isEqualTo(400f)
        assertThat(stickerPackLimitHeightPx(320f, 400f)).isEqualTo(320f)
    }

    @Test
    fun `the bottom pack bar shows only on the sticker tab`() {
        // Kristin 2026-12-03: fixed bottom pack bar (install
        // plus + pack icons) is sticker-tab only; the search
        // bar's left slot is the magnifier on every tab.
        assertThat(pickerShowsStickerPackBar(EmojiPickerTab.STICKER)).isTrue()
        assertThat(pickerShowsStickerPackBar(EmojiPickerTab.EMOJI)).isFalse()
        assertThat(pickerShowsStickerPackBar(EmojiPickerTab.GIF)).isFalse()
    }

    @Test
    fun `active sticker section follows the first visible item`() {
        val starts = listOf(0, 25, 60)
        assertThat(activeStickerSection(starts, 0)).isEqualTo(0)
        assertThat(activeStickerSection(starts, 24)).isEqualTo(0)
        assertThat(activeStickerSection(starts, 25)).isEqualTo(1)
        assertThat(activeStickerSection(starts, 59)).isEqualTo(1)
        assertThat(activeStickerSection(starts, 60)).isEqualTo(2)
        assertThat(activeStickerSection(starts, 500)).isEqualTo(2)
    }

    @Test
    fun `no pack is active while recently used is at the top`() {
        // Recents header + row occupy items 0-1, so the first
        // pack section starts at 2 (Kristin 2026-12-17: opening
        // the drawer shows Recently used first, with no pack
        // highlighted in the bottom bar).
        val starts = listOf(2, 27)
        assertThat(activeStickerSection(starts, 0)).isEqualTo(-1)
        assertThat(activeStickerSection(starts, 1)).isEqualTo(-1)
        assertThat(activeStickerSection(starts, 2)).isEqualTo(0)
        assertThat(activeStickerSection(starts, 27)).isEqualTo(1)
    }

    @Test
    fun `a section that emits nothing never becomes active`() {
        // Built-in section hidden while searching: start -1.
        val starts = listOf(-1, 0, 12)
        assertThat(activeStickerSection(starts, 0)).isEqualTo(1)
        assertThat(activeStickerSection(starts, 12)).isEqualTo(2)
    }
}
