/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 36 — the image tile paints the bubble colour behind the
 * image ONLY when no image will render (a note whose decrypt is
 * pending or failed). A loaded image shows the thread behind its
 * transparent pixels, so a sticker renders bare — round 34
 * painted the colour unconditionally, which put a blue tile
 * behind every sticker in threads AND notes (both render through
 * the same `ImagePreview`).
 */
class MediaAttachmentBubbleTest {

    @Test
    fun `plain path never paints the placeholder, with or without a model`() {
        // The plain path always has an image to try (or the error
        // painter's tile on failure) — it never needs the
        // placeholder, so a transparent sticker stays bare.
        assertThat(imagePreviewShowsPlaceholderBackground(false, null)).isFalse()
        assertThat(imagePreviewShowsPlaceholderBackground(false, ByteArray(0))).isFalse()
    }

    @Test
    fun `note path paints the placeholder while the decrypt is pending`() {
        assertThat(imagePreviewShowsPlaceholderBackground(true, null)).isTrue()
    }

    @Test
    fun `note path with decrypted bytes paints no placeholder - the sticker stays bare`() {
        assertThat(imagePreviewShowsPlaceholderBackground(true, ByteArray(0))).isFalse()
    }

    /**
     * Round 72 — the caption-less overlay timestamp pill sits 8dp
     * above the thumbnail's bottom edge when nothing hangs off it.
     * [BubbleReactionOverlay] reserves 20dp below the thumbnail for
     * the reaction badge (10dp for the group avatar), which pushes the
     * pill's anchor — the outer Box's bottom edge — down by that
     * reserve: uncompensated, the pill landed 12dp BELOW the
     * thumbnail in the badge's own band, and the badge covered the
     * pill's right end (the lock). The padding below compensates
     * the reserve, so the pill keeps its spot over the thumbnail —
     * 4dp higher still with a reaction, the same 8dp clearance the
     * text bubbles keep. With more attachments the pill anchors to
     * the last thumbnail, which carries no reserve, so it keeps the
     * usual 8dp whatever hangs off the first one.
     */
    @Test
    fun `overlay pill keeps its 8dp spot with no reaction and no avatar`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = false,
                hasBottomAvatar = false,
                hasMoreAttachments = false,
            ),
        ).isEqualTo(8.dp)
    }

    @Test
    fun `overlay pill compensates the 20dp badge reserve and lifts 4dp clear of the badge`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = true,
                hasBottomAvatar = false,
                hasMoreAttachments = false,
            ),
        ).isEqualTo(32.dp)
    }

    @Test
    fun `overlay pill compensates the 10dp avatar reserve to keep its 8dp spot`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = false,
                hasBottomAvatar = true,
                hasMoreAttachments = false,
            ),
        ).isEqualTo(18.dp)
    }

    @Test
    fun `overlay pill with reaction and avatar compensates the badge reserve, not both`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = true,
                hasBottomAvatar = true,
                hasMoreAttachments = false,
            ),
        ).isEqualTo(32.dp)
    }

    @Test
    fun `overlay pill keeps 8dp with more attachments whatever hangs off the first thumbnail`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = true,
                hasBottomAvatar = true,
                hasMoreAttachments = true,
            ),
        ).isEqualTo(8.dp)
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = false,
                hasBottomAvatar = true,
                hasMoreAttachments = true,
            ),
        ).isEqualTo(8.dp)
    }
}
