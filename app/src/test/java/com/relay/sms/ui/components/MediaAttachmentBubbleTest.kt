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
import com.relay.sms.domain.model.Message
import com.relay.sms.stickers.stickerContentScale
import com.relay.sms.stickers.stickerModelCacheKey
import com.relay.sms.stickers.videoFrameCacheKey
import com.relay.sms.ui.screens.thread.mediaSendingProgressVisible
import org.junit.jupiter.api.Test
import java.io.File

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
    fun `sending bar shows only on a pending outgoing photo or video`() {
        fun attachment(mime: String, name: String? = "photo.jpg") = Attachment(
            id = 1L,
            messageId = 1L,
            mimeType = mime,
            fileName = name,
            sizeBytes = 0L,
            localUri = "file",
            width = 800,
            height = 600,
            durationMs = null,
        )
        fun message(
            direction: Message.Direction = Message.Direction.OUTGOING,
            status: Message.Status = Message.Status.PENDING,
        ) = Message(
            id = 1L,
            conversationId = 1L,
            address = "+33611111111",
            body = "",
            type = Message.Type.MMS,
            direction = direction,
            date = 0L,
            dateSent = null,
            read = true,
            starred = false,
            status = status,
            errorCode = null,
            attachmentsCount = 1,
            subId = null,
            scheduledAt = null,
        )
        val photo = listOf(attachment("image/jpeg"))
        assertThat(mediaSendingProgressVisible(message(), photo)).isTrue()
        assertThat(
            mediaSendingProgressVisible(
                message(),
                listOf(attachment("video/mp4", "clip.mp4")),
            ),
        ).isTrue()
        // Sent, scheduled, incoming, sticker and file rows: no bar.
        assertThat(
            mediaSendingProgressVisible(
                message(status = Message.Status.SENT),
                photo,
            ),
        ).isFalse()
        assertThat(
            mediaSendingProgressVisible(
                message(status = Message.Status.SCHEDULED),
                photo,
            ),
        ).isFalse()
        assertThat(
            mediaSendingProgressVisible(
                message(direction = Message.Direction.INCOMING),
                photo,
            ),
        ).isFalse()
        assertThat(
            mediaSendingProgressVisible(
                message(),
                listOf(attachment("image/webp", "sticker-cat.webp")),
            ),
        ).isFalse()
        assertThat(
            mediaSendingProgressVisible(
                message(),
                listOf(attachment("application/pdf", "doc.pdf")),
            ),
        ).isFalse()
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
        // Long caption: never joined — the image-width bar
        // squeezed a long MMS text into a narrow column
        // (Kristin 2026-12-06); it separates to the normal
        // bubble width. At the cap it still joins.
        assertThat(
            mediaCaptionJoined(
                true,
                listOf(attachment("image/jpeg")),
                body = "x".repeat(JOINED_CAPTION_MAX_CHARS),
            ),
        ).isTrue()
        assertThat(
            mediaCaptionJoined(
                true,
                listOf(attachment("image/jpeg")),
                body = "x".repeat(JOINED_CAPTION_MAX_CHARS + 1),
            ),
        ).isFalse()
    }

    @Test
    fun `separate caption uses normal bubble width`() {
        assertThat(MEDIA_CAPTION_MAX_WIDTH).isEqualTo(320.dp)
        assertThat(MEDIA_CAPTION_MAX_WIDTH).isGreaterThan(MEDIA_IMAGE_WIDTH)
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
        assertThat(imagePreviewClipShape(true, false, false, rounded))
            .isEqualTo(RectangleShape)
        assertThat(imagePreviewClipShape(false, false, false, rounded))
            .isEqualTo(rounded)
        assertThat(imagePreviewClipShape(true, true, false, rounded))
            .isEqualTo(rounded)
        // Expanded group members keep the rounded photo clip even
        // when a small PNG/WebP is sticker-shaped by size alone.
        assertThat(imagePreviewClipShape(true, false, true, rounded))
            .isEqualTo(rounded)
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
     * Kristin 2026-12-16 — an old sticker (Nov 12, Michelle's
     * thread) rendered boxed/cropped huge while fresh sends
     * stayed bare: the old row carries neither the `sticker-`
     * name marker (stripped before round 33) nor stored
     * dimensions, so it fell through to the cover-crop photo
     * tile. A lone PNG/WebP with unknown dimensions now probes
     * its header; a sticker-shaped result renders bare. Photos
     * (JPEG, or known large dimensions) never probe.
     */
    @Test
    fun `legacy sticker row probes dimensions, photos do not`() {
        fun attachment(
            mime: String,
            name: String?,
            width: Int? = null,
            height: Int? = null,
        ) = Attachment(
            id = 1L,
            messageId = 1L,
            mimeType = mime,
            fileName = name,
            sizeBytes = 0L,
            localUri = "file",
            width = width,
            height = height,
            durationMs = null,
        )
        // The legacy row: generated name, no dimensions.
        val legacy = attachment("image/png", "in-1731400000000-abcd1234.png")
        assertThat(legacy.needsStickerDimensionProbe()).isTrue()
        assertThat(legacy.isAnimatedStickerCandidate()).isFalse()
        // Probed 512×512 transparent: now a sticker, bare Fit
        // path, no grouping/save disc.
        val probed = legacy.withProbedDimensions(
            ProbedImageDimensions(512, 512, hasTransparency = true),
        )
        assertThat(probed.isAnimatedStickerCandidate()).isTrue()
        assertThat(probed.isStickerAttachment()).isTrue()
        assertThat(probed.needsStickerDimensionProbe()).isFalse()
        // Probed sticker-sized but fully opaque: a greeting
        // card the carrier downscaled (Maria's bunny cards,
        // Kristin 2026-12-28) — photo path, saveable, and no
        // further probe once verdicted.
        val card = legacy.withProbedDimensions(
            ProbedImageDimensions(426, 512, hasTransparency = false),
        )
        assertThat(card.isAnimatedStickerCandidate()).isFalse()
        assertThat(card.isStickerAttachment()).isFalse()
        assertThat(card.isSaveableImage()).isTrue()
        assertThat(card.needsStickerDimensionProbe()).isFalse()
        // Probed large: a real PNG photo, stays on the photo path.
        val photo = legacy.withProbedDimensions(ProbedImageDimensions(2048, 1536))
        assertThat(photo.isAnimatedStickerCandidate()).isFalse()
        assertThat(photo.isStickerAttachment()).isFalse()
        // WebP legacy rows probe too; JPEG photos and marked
        // rows never do. A dimensioned sticker-shaped row
        // probes for the transparency verdict (stored shape
        // alone misread Maria's opaque cards as stickers); a
        // larger-than-canvas row never does.
        assertThat(
            attachment("image/webp", "out-1731400000000-abcd1234.webp")
                .needsStickerDimensionProbe(),
        ).isTrue()
        assertThat(
            attachment("image/jpeg", "in-1731400000000-abcd1234.jpg")
                .needsStickerDimensionProbe(),
        ).isFalse()
        assertThat(
            attachment("image/png", "sticker-1f602-512.png")
                .needsStickerDimensionProbe(),
        ).isFalse()
        assertThat(
            attachment("image/png", "in-1.png", width = 512, height = 512)
                .needsStickerDimensionProbe(),
        ).isTrue()
        assertThat(
            attachment("image/png", "in-2.png", width = 1080, height = 512)
                .needsStickerDimensionProbe(),
        ).isFalse()
        // A marker mid-name (staging/promotion renames) is a
        // sticker for grouping/save purposes too.
        assertThat(
            attachment("image/png", "out-sticker-1.png").isStickerAttachment(),
        ).isTrue()
    }

    /**
     * The lone sticker tile follows the sticker's real aspect at
     * tile width, capped at the square box: square stickers are
     * unchanged, a wide sticker loses its empty transparent
     * bands, a portrait one cannot swallow the thread, and
     * unknown dimensions keep the square box (stable height
     * while the legacy probe runs).
     */
    @Test
    fun `sticker tile height follows aspect capped at square`() {
        assertThat(stickerTileHeight(512, 512)).isEqualTo(240.dp)
        assertThat(stickerTileHeight(512, 384)).isEqualTo(180.dp)
        assertThat(stickerTileHeight(384, 512)).isEqualTo(240.dp)
        assertThat(stickerTileHeight(512, 128)).isEqualTo(80.dp)
        assertThat(stickerTileHeight(null, null)).isEqualTo(240.dp)
        assertThat(stickerTileHeight(0, 512)).isEqualTo(240.dp)
    }

    /**
     * Scrolling an old thread crashed at the first unreadable
     * legacy image: the probe cache stored its null miss in a
     * ConcurrentHashMap, which rejects null values. A miss must
     * be remembered as attempted without storing null, so the
     * tile keeps photo rendering and does not re-probe.
     */
    @Test
    fun `unreadable legacy image probe miss is cached safely`() {
        val unreadable = Attachment(
            id = 9_876_543_210L,
            messageId = 1L,
            mimeType = "image/png",
            fileName = "in-unreadable.png",
            sizeBytes = 123L,
            localUri = "missing-unreadable-file",
            width = null,
            height = null,
            durationMs = null,
        )
        assertThat(hasProbedDimensions(unreadable)).isFalse()
        cacheProbedDimensions(unreadable, null)
        assertThat(hasProbedDimensions(unreadable)).isTrue()
        assertThat(cachedProbedDimensions(unreadable)).isNull()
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

    /**
     * Kristin 2026-12-05 — opening a group-SMS stack flashed:
     * the front photo went dark, then faded back (the Coil
     * crossfade from the dark fallback tile after the stack
     * card became a member bubble). Grouped surfaces — the
     * uniform stack tile and the expanded natural-aspect
     * member — never crossfade; a lone photo keeps its fade.
     */
    @Test
    fun `grouped photos never crossfade in`() {
        assertThat(imagePreviewCrossfade(false, false)).isTrue()
        assertThat(imagePreviewCrossfade(true, false)).isFalse()
        assertThat(imagePreviewCrossfade(false, true)).isFalse()
        assertThat(imagePreviewCrossfade(true, true)).isFalse()
    }

    /**
     * Kristin 2026-12-10 — HD image send flashed at
     * Processing→Sending and progress→sent: each state
     * reloaded the tile under a different cache key. The
     * reassembled tile keys by transfer id (the key the
     * Processing/Sending tile decoded under) and never
     * crossfades; ordinary files keep URI + size.
     */
    @Test
    fun `hd tile keys by transfer and never crossfades`() {
        val tid = "0123456789abcdef0123456789abcdef"
        assertThat(
            hdTileTransferId("/data/cache/chunked_media/$tid.jpg"),
        ).isEqualTo(tid)
        assertThat(
            hdTileTransferId("/data/cache/chunked_media/$tid.thumb.jpg"),
        ).isEqualTo(tid)
        assertThat(hdTileTransferId("/data/files/photo.jpg")).isNull()
        assertThat(
            hdTileTransferId("/data/cache/chunked_media/photo.jpg"),
        ).isNull()
        assertThat(
            imagePreviewCrossfade(false, false, isHdTile = true),
        ).isFalse()
    }

    /**
     * Kristin 2026-12-26 — an HD video completing flashed
     * the solid bubble colour for a split second between
     * the Sending card's thumbnail and the sent bubble's
     * thumbnail: the video bubble keyed its frame by file
     * length+mtime, missing the transfer-key entry the
     * Sending card decoded. A reassembled HD video keys
     * memory and disk by transfer id, like the photo tile;
     * a plain video keeps its source+size frame key and a
     * decrypted override caches nothing.
     */
    @Test
    fun `hd video frame keys by transfer like the sending card`() {
        val tid = "0123456789abcdef0123456789abcdef"
        fun video(uri: String) = Attachment(
            id = 7L,
            messageId = 1L,
            mimeType = "video/mp4",
            fileName = "clip.mp4",
            sizeBytes = 3_200_000L,
            localUri = uri,
            width = null,
            height = null,
            durationMs = null,
        )
        val hd = video("/data/cache/chunked_media/$tid.mp4")
        assertThat(videoPreviewMemoryCacheKey(false, hd))
            .isEqualTo("relay-hd-tile-$tid")
        assertThat(videoPreviewDiskCacheKey(false, hd))
            .isEqualTo("relay-hd-tile-$tid")
        val plain = video("content://mms/part/7")
        assertThat(videoPreviewMemoryCacheKey(false, plain))
            .isEqualTo(videoFrameCacheKey(plain))
        assertThat(videoPreviewDiskCacheKey(false, plain))
            .isEqualTo(videoFrameCacheKey(plain))
        assertThat(videoPreviewMemoryCacheKey(true, hd)).isNull()
        assertThat(videoPreviewDiskCacheKey(true, hd)).isNull()
    }

    /**
     * The stack-tap preload warms the shared cache under the
     * exact key the expanded members read (URI + size), skips
     * attachments without bytes on disk, and caps how many
     * thumbnails one tap decodes.
     */
    @Test
    fun `group preload selection skips missing bytes and caps the count`() {
        fun attachment(id: Long, uri: String) = Attachment(
            id = id,
            messageId = 1L,
            mimeType = "image/jpeg",
            fileName = "photo$id.jpg",
            sizeBytes = 100L + id,
            localUri = uri,
            width = 800,
            height = 600,
            durationMs = null,
        )
        assertThat(imagePreviewCacheKey(attachment(3L, "content://mms/part/3")))
            .isEqualTo("content://mms/part/3:103")
        val many = (1L..40L).map { attachment(it, "/files/$it.jpg") } +
            attachment(99L, "")
        val selected = imageGroupPreloadAttachments(many)
        assertThat(selected).hasSize(IMAGE_GROUP_PRELOAD_LIMIT)
        assertThat(selected.first().id).isEqualTo(1L)
        assertThat(selected.map { it.id }).doesNotContain(99L)
        assertThat(
            imageGroupPreloadAttachments(listOf(attachment(99L, ""))),
        ).isEmpty()
    }

    /**
     * Kristin 2026-12-05 — fast scrolling made an animated
     * sticker vanish then snap back, and a video preview go
     * grey then snap in: both re-decoded on every remount
     * because their cache identity was the fresh model
     * instance / a per-bubble loader. The keys are content-
     * and source-stable across remounts instead.
     */
    @Test
    fun `sticker and video cache keys are stable across remounts`() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        assertThat(stickerModelCacheKey(bytes.copyOf()))
            .isEqualTo(stickerModelCacheKey(bytes))
        assertThat(stickerModelCacheKey(byteArrayOf(1, 2, 3, 5)))
            .isNotEqualTo(stickerModelCacheKey(bytes))
        assertThat(stickerModelCacheKey(File("/files/sticker.webp")))
            .isEqualTo(stickerModelCacheKey("/files/sticker.webp"))
        assertThat(stickerModelCacheKey(null)).isNull()
        assertThat(stickerModelCacheKey(42)).isNull()

        fun video(size: Long) = Attachment(
            id = 7L,
            messageId = 1L,
            mimeType = "video/mp4",
            fileName = "clip.mp4",
            sizeBytes = size,
            localUri = "/files/clip.mp4",
            width = null,
            height = null,
            durationMs = null,
        )
        assertThat(videoFrameCacheKey(video(100L)))
            .isEqualTo(videoFrameCacheKey(video(100L)))
        // A file landing/growing at the same path reloads.
        assertThat(videoFrameCacheKey(video(200L)))
            .isNotEqualTo(videoFrameCacheKey(video(100L)))
    }

    /**
     * Kristin 2026-12-05 — a landscape GIF was cover-cropped
     * into the portrait photo tile, cutting its sides and text
     * off. A GIF fits its whole frame at its real aspect
     * (height capped to the photo tile); unknown dimensions
     * start at a 4:3 tile and re-size from the decoded size.
     */
    @Test
    fun `gif fits whole frame at real aspect, photos keep cover tile`() {
        fun attachment(mime: String, name: String?) = Attachment(
            id = 1L,
            messageId = 1L,
            mimeType = mime,
            fileName = name,
            sizeBytes = 0L,
            localUri = "file",
            width = null,
            height = null,
            durationMs = null,
        )
        assertThat(attachment("image/gif", "x.gif").isGifAttachment()).isTrue()
        assertThat(attachment("application/octet-stream", "x.GIF").isGifAttachment())
            .isTrue()
        assertThat(attachment("image/jpeg", "x.jpg").isGifAttachment()).isFalse()
        assertThat(imagePreviewContentScale(isGif = true)).isEqualTo(ContentScale.Fit)
        assertThat(imagePreviewContentScale(isGif = false)).isEqualTo(ContentScale.Crop)
        // Landscape 480×270 at 240dp wide: 135dp tall, no crop.
        assertThat(gifTileHeight(480, 270)).isEqualTo(135.dp)
        // Square and portrait cap at the photo tile height.
        assertThat(gifTileHeight(480, 480)).isEqualTo(240.dp)
        assertThat(gifTileHeight(270, 480)).isEqualTo(MEDIA_IMAGE_HEIGHT)
        // Extreme panorama keeps a usable tile; unknown dims 4:3.
        assertThat(gifTileHeight(1920, 240)).isEqualTo(80.dp)
        assertThat(gifTileHeight(null, null)).isEqualTo(180.dp)
        assertThat(gifTileHeight(0, 270)).isEqualTo(180.dp)
    }

    /**
     * Kristin 2026-12-08 — long generated file names trim to
     * head + ellipsis + extension on the file card, and the
     * download icon shows only when bytes are saveable (never
     * ciphertext behind an override with no decrypted bytes).
     */
    @Test
    fun `file card trims long names and gates the download icon`() {
        assertThat(trimFileNameForDisplay("report.pdf")).isEqualTo("report.pdf")
        assertThat(trimFileNameForDisplay("out-1796144215323-1c6b1ae5.txt"))
            .isEqualTo("out-1796144215...txt")
        assertThat(trimFileNameForDisplay("a-very-long-name-without-extension"))
            .isEqualTo("a-very-long-name-...")

        fun attachment(uri: String) = Attachment(
            id = 1L,
            messageId = 1L,
            mimeType = "text/plain",
            fileName = "out-1796144215323-1c6b1ae5.txt",
            sizeBytes = 10L,
            localUri = uri,
            width = null,
            height = null,
            durationMs = null,
        )
        assertThat(fileCardShowsDownload(attachment("file"), null)).isTrue()
        assertThat(fileCardShowsDownload(attachment(""), null)).isFalse()
        val noBytes = MediaPreviewOverrides(
            imageModel = { null },
            onOpen = {},
        )
        assertThat(fileCardShowsDownload(attachment("file"), noBytes)).isFalse()
        val withBytes = MediaPreviewOverrides(
            imageModel = { ByteArray(1) },
            onOpen = {},
        )
        assertThat(fileCardShowsDownload(attachment("file"), withBytes)).isTrue()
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
