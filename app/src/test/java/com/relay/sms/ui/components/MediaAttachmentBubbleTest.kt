/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.stickers.stickerContentScale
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
     * text bubbles keep. The overlay wraps the whole stack, so
     * the reserve is always at its bottom.
     */
    @Test
    fun `overlay pill keeps its 8dp spot with no reaction and no avatar`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = false,
                hasBottomAvatar = false,
            ),
        ).isEqualTo(8.dp)
    }

    @Test
    fun `overlay pill compensates the 20dp badge reserve and lifts 4dp clear of the badge`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = true,
                hasBottomAvatar = false,
            ),
        ).isEqualTo(32.dp)
    }

    @Test
    fun `overlay pill compensates the 10dp avatar reserve to keep its 8dp spot`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = false,
                hasBottomAvatar = true,
            ),
        ).isEqualTo(18.dp)
    }

    @Test
    fun `overlay pill with reaction and avatar compensates the badge reserve, not both`() {
        assertThat(
            overlayTimestampBottomPadding(
                hasVisibleReaction = true,
                hasBottomAvatar = true,
            ),
        ).isEqualTo(32.dp)
    }

    @Test
    fun `joined caption only for a single captioned image or video`() {
        fun attachment(mime: String) = Attachment(
            id = 1L,
            messageId = 1L,
            mimeType = mime,
            fileName = null,
            sizeBytes = 0L,
            localUri = "file",
            width = null,
            height = null,
            durationMs = null,
        )
        assertThat(mediaCaptionJoined(true, listOf(attachment("image/jpeg")))).isTrue()
        assertThat(mediaCaptionJoined(true, listOf(attachment("video/mp4")))).isTrue()
        // Multi-image: the caption is a regular text bubble
        // below the images, never a joined bar.
        assertThat(
            mediaCaptionJoined(
                true,
                listOf(attachment("image/jpeg"), attachment("image/png")),
            ),
        ).isFalse()
        // No caption, a file tile, or a mixed stack: separate box.
        assertThat(mediaCaptionJoined(false, listOf(attachment("image/jpeg")))).isFalse()
        assertThat(mediaCaptionJoined(true, listOf(attachment("application/pdf")))).isFalse()
        assertThat(
            mediaCaptionJoined(
                true,
                listOf(attachment("image/jpeg"), attachment("application/pdf")),
            ),
        ).isFalse()
        assertThat(mediaCaptionJoined(true, emptyList())).isFalse()
        // Emoji-only caption: never joined — big, no fill,
        // below the fully rounded image.
        assertThat(
            mediaCaptionJoined(true, listOf(attachment("image/jpeg")), body = "😊"),
        ).isFalse()
    }

    /**
     * Group-caption fix — a group caption's timestamp drops to
     * its own row below the caption (the inset row put it beside
     * the caption's last line, under the sender avatar hanging
     * off the bubble's bottom-start corner). 1:1 threads and
     * notes pass `isGroup = false` and keep the inset row.
     */
    @Test
    fun `caption timestamp own row in groups only`() {
        assertThat(mediaCaptionTimestampOwnRow(isGroup = true)).isTrue()
        assertThat(mediaCaptionTimestampOwnRow(isGroup = false)).isFalse()
    }

    /**
     * Kristin 2026-12-04 — an animated thumbs-up was cut off at
     * the top in the thread: the sticker branch crop-scaled into
     * its square box under a rounded clip. A sticker now always
     * fits its whole canvas and a lone sticker preview carries
     * no rounded clip; photos and the uniform stack tile keep
     * theirs.
     */
    @Test
    fun `sticker scale never crops and lone sticker preview is unclipped`() {
        assertThat(stickerContentScale(ContentScale.Crop)).isEqualTo(ContentScale.Fit)
        assertThat(stickerContentScale(ContentScale.Fit)).isEqualTo(ContentScale.Fit)
        val rounded = RoundedCornerShape(24.dp)
        assertThat(imagePreviewClipShape(true, false, rounded))
            .isEqualTo(RectangleShape)
        assertThat(imagePreviewClipShape(false, false, rounded)).isEqualTo(rounded)
        assertThat(imagePreviewClipShape(true, true, rounded)).isEqualTo(rounded)
    }

    /**
     * Kristin 2026-12-04 — odd-sized small PNG/WebP photos are
     * sticker-shaped by size, and the sticker renderer's Fit
     * left grouped front/back layers mismatched with side
     * gaps. Grouped members (uniform stack tile or expanded
     * natural aspect) cover-crop like photos; only a lone
     * sticker keeps the Fit renderer.
     */
    @Test
    fun `grouped photos never use the sticker fit renderer`() {
        assertThat(imagePreviewUsesStickerRenderer(true, false, false)).isTrue()
        assertThat(imagePreviewUsesStickerRenderer(true, true, false)).isFalse()
        assertThat(imagePreviewUsesStickerRenderer(true, false, true)).isFalse()
        assertThat(imagePreviewUsesStickerRenderer(false, true, false)).isFalse()
    }

    /**
     * Kristin's smallest-image rule: the most constrained
     * visible layer sets the stack tile height, clamped to
     * 200–325dp; unknown dimensions keep the uniform tile.
     */
    @Test
    fun `stack tile height follows the smallest visible image`() {
        // Square front + portrait back: square tile, no zoom.
        assertThat(stackTileHeight(listOf(512 to 512, 512 to 768)))
            .isEqualTo(240.dp)
        // All portrait: full uniform tile.
        assertThat(stackTileHeight(listOf(512 to 768, 512 to 1024)))
            .isEqualTo(MEDIA_IMAGE_HEIGHT)
        // Panorama cannot flatten the stack.
        assertThat(stackTileHeight(listOf(1024 to 256, 512 to 768)))
            .isEqualTo(200.dp)
        // Unknown dimensions: fixed uniform tile.
        assertThat(stackTileHeight(listOf(null to null, 0 to 512)))
            .isEqualTo(MEDIA_IMAGE_HEIGHT)
    }

    @Test
    fun `joined shapes round only the outer corners`() {
        val media = joinedMediaShape()
        assertThat(media.topStart).isEqualTo(CornerSize(24.dp))
        assertThat(media.topEnd).isEqualTo(CornerSize(24.dp))
        assertThat(media.bottomStart).isEqualTo(CornerSize(0.dp))
        assertThat(media.bottomEnd).isEqualTo(CornerSize(0.dp))
        val caption = joinedCaptionShape()
        assertThat(caption.topStart).isEqualTo(CornerSize(0.dp))
        assertThat(caption.topEnd).isEqualTo(CornerSize(0.dp))
        assertThat(caption.bottomStart).isEqualTo(CornerSize(24.dp))
        assertThat(caption.bottomEnd).isEqualTo(CornerSize(24.dp))
    }
}
