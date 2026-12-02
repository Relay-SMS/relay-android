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
    fun `the install plus shows only on the sticker tab`() {
        // Installing a pack is a sticker-tab action: the emoji
        // and GIF search boxes keep the close button.
        assertThat(pickerShowsAddButton(EmojiPickerTab.STICKER, hasAddAction = true)).isTrue()
        assertThat(pickerShowsAddButton(EmojiPickerTab.EMOJI, hasAddAction = true)).isFalse()
        assertThat(pickerShowsAddButton(EmojiPickerTab.GIF, hasAddAction = true)).isFalse()
    }

    @Test
    fun `no install opener means no plus on any tab`() {
        assertThat(pickerShowsAddButton(EmojiPickerTab.STICKER, hasAddAction = false)).isFalse()
        assertThat(pickerShowsAddButton(EmojiPickerTab.EMOJI, hasAddAction = false)).isFalse()
        assertThat(pickerShowsAddButton(EmojiPickerTab.GIF, hasAddAction = false)).isFalse()
    }
}
