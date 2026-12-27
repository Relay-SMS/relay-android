/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.net.Uri
import androidx.compose.ui.unit.Dp
import coil.request.ImageRequest
import com.relay.sms.domain.model.Attachment
import com.relay.sms.stickers.hdTileCacheKey
import com.relay.sms.stickers.mediaTileCacheKey
import com.relay.sms.stickers.stickerImageLoader
import com.relay.sms.stickers.videoFrameCacheKey
import kotlin.math.roundToInt

internal fun imagePreviewTileHeight(
    uniformTile: Boolean,
    uniformTileHeight: androidx.compose.ui.unit.Dp,
    isGif: Boolean,
    naturalAspect: Boolean,
    attachment: Attachment,
    loadedGifSize: Pair<Int, Int>?,
): androidx.compose.ui.unit.Dp = when {
    uniformTile -> uniformTileHeight
    isGif -> gifTileHeight(
        widthPx = attachment.width ?: loadedGifSize?.first,
        heightPx = attachment.height ?: loadedGifSize?.second,
    )
    else -> naturalAspectTileHeight(
        naturalAspect = naturalAspect,
        widthPx = attachment.width,
        heightPx = attachment.height,
    )
}

internal fun imagePreviewModelCacheKey(
    hasOverride: Boolean,
    systemPartUri: Uri?,
    attachment: Attachment,
): String? = when {
    hasOverride -> null
    systemPartUri != null -> "mms-part:$systemPartUri:${attachment.sizeBytes}"
    else -> imagePreviewCacheKey(attachment)
}

/**
 * The Coil MEMORY cache key for a photo preview: the staged
 * chip / optimistic tile entry (length+mtime, survives the
 * promotion rename) for a local file, so the real bubble
 * paints the SAME bitmap on its first frame instead of
 * reloading through a blank/crossfade — the flash at the
 * Processing -> Sending swap (Kristin 2026-12-22). HD tiles
 * keep the transfer key; overrides/system parts keep theirs
 * ([imagePreviewModelCacheKey], also the disk key).
 * Pure, unit-tested.
 */
internal fun imagePreviewMemoryCacheKey(
    hasOverride: Boolean,
    systemPartUri: android.net.Uri?,
    isHdTile: Boolean,
    attachment: Attachment,
): String? {
    if (!hasOverride && systemPartUri == null && !isHdTile) {
        val file = attachment.modeleImage() as? java.io.File
        if (file != null && file.isFile) return mediaTileCacheKey(file)
    }
    return imagePreviewModelCacheKey(hasOverride, systemPartUri, attachment)
}

internal fun loadedGifSizeOrNull(
    width: Float,
    height: Float,
): Pair<Int, Int>? =
    if (width.isPositiveFinite() && height.isPositiveFinite()) {
        width.roundToInt() to height.roundToInt()
    } else {
        null
    }

private fun Float.isPositiveFinite(): Boolean = isFinite() && this > 0f

/**
 * Whether [ImagePreview] crossfades its photo in. Grouped
 * surfaces never do: the collapsed stack's cards and the
 * expanded members are the same photos changing composition
 * identity, and a crossfade from the dark fallback tile is
 * the flash Kristin filmed on opening a group-SMS stack
 * (2026-12-05) — the front photo went dark for ~100ms, then
 * faded back. The shared loader's memory cache (plus the
 * tap-time preload, [preloadImageGroupAttachments]) makes
 * grouped photos paint solid on the first frame instead.
 * A lone photo keeps the gentle fade on first load.
 * Pure, unit-tested.
 */
internal fun imagePreviewCrossfade(
    uniformTile: Boolean,
    naturalAspect: Boolean,
    isHdTile: Boolean = false,
): Boolean = !uniformTile && !naturalAspect && !isHdTile

/**
 * The Coil memory/disk cache key for a plain photo preview:
 * URI + size, so an HD reassembled file landing at the same
 * path reloads (see [ImagePreview]). The group preload uses
 * the same key, or it would warm a cache entry the expanded
 * members never read.
 *
 * A reassembled HD tile (`chunked_media/<transferId>.<ext>`)
 * instead keys by transfer id alone — the same key the
 * Processing/Sending tile decoded under — so the sent bubble
 * paints the cached bitmap on its first frame instead of
 * reloading and flashing blank (Kristin 2026-12-10).
 */
internal fun imagePreviewCacheKey(attachment: Attachment): String {
    val transferId = hdTileTransferId(attachment.localUri)
    return if (transferId != null) {
        hdTileCacheKey(transferId)
    } else {
        "${attachment.localUri}:${attachment.sizeBytes}"
    }
}

/**
 * The Coil MEMORY cache key for a video first frame. A
 * reassembled HD video (`chunked_media/<transferId>.mp4`)
 * keys by transfer id — the entry the Sending card and the
 * complete placeholder decoded under — so the sent bubble
 * paints that same frame synchronously instead of missing
 * the cache, showing the solid bubble colour with a play
 * icon for a split second, then snapping the thumbnail in
 * (Kristin 2026-12-26, HD video completion flash; the photo
 * path already keyed this way, video did not). A plain
 * local file keeps the staged chip / optimistic tile entry
 * (length+mtime); anything else keeps the stable
 * source+size frame key. Pure, unit-tested.
 */
internal fun videoPreviewMemoryCacheKey(
    hasOverride: Boolean,
    attachment: Attachment,
): String? {
    if (hasOverride) return null
    hdTileTransferId(attachment.localUri)?.let { return hdTileCacheKey(it) }
    if (!attachment.localUri.startsWith("content://")) {
        val file = java.io.File(attachment.localUri)
        if (file.isFile) return mediaTileCacheKey(file)
    }
    return videoFrameCacheKey(attachment)
}

/**
 * The Coil DISK cache key for a video first frame: the
 * transfer key for a reassembled HD video (same entry the
 * Sending card wrote), the stable source+size key
 * otherwise, null for a decrypted override (never cached
 * to disk). Pure, unit-tested.
 */
internal fun videoPreviewDiskCacheKey(
    hasOverride: Boolean,
    attachment: Attachment,
): String? {
    if (hasOverride) return null
    hdTileTransferId(attachment.localUri)?.let { return hdTileCacheKey(it) }
    return videoFrameCacheKey(attachment)
}

/** Transfer id of a reassembled HD tile path, or null for any other file. */
internal fun hdTileTransferId(localUri: String): String? {
    if (!localUri.contains("/chunked_media/")) return null
    val stem = localUri.substringAfterLast('/').substringBefore('.')
    val isTransferId = stem.length == 32 &&
        stem.all { it in '0'..'9' || it in 'a'..'f' }
    return stem.takeIf { isTransferId }
}

/**
 * The attachments a stack tap warms before the spill: the
 * first [IMAGE_GROUP_PRELOAD_LIMIT] with bytes on disk, in
 * group order. Members past the cap decode when scrolled to,
 * like any photo; warming an unbounded group would decode
 * hundreds of thumbnails into the shared cache for nothing.
 * Pure, unit-tested.
 */
internal fun imageGroupPreloadAttachments(
    attachments: List<Attachment>,
): List<Attachment> = attachments
    .filter { it.localUri.isNotBlank() }
    .take(IMAGE_GROUP_PRELOAD_LIMIT)

/** How many group photos a stack tap preloads (see above). */
internal const val IMAGE_GROUP_PRELOAD_LIMIT = 24

/**
 * Warms the shared loader's memory cache with a photo
 * group's thumbnails while the tapped stack scrolls to the
 * top, so every member is already decoded when the spill
 * reveals it — a member first composed mid-unfold otherwise
 * paints the dark fallback tile until its decode lands,
 * flashing inside the unfold (Kristin 2026-12-05). Same
 * request shape as [ImagePreview] (size cap + cache key),
 * or the warm entry would not be the one read back.
 * Fire-and-forget: a failed preload just leaves the normal
 * load path. Plain attachments only — the caller passes the
 * group's effective photos, never decrypted overrides.
 */
internal fun preloadImageGroupAttachments(
    context: android.content.Context,
    attachments: List<Attachment>,
) {
    val loader = stickerImageLoader(context)
    for (attachment in imageGroupPreloadAttachments(attachments)) {
        loader.enqueue(
            ImageRequest.Builder(context)
                .data(attachment.modeleImage())
                .size(THUMBNAIL_PX)
                .memoryCacheKey(imagePreviewCacheKey(attachment))
                .diskCacheKey(imagePreviewCacheKey(attachment))
                .build(),
        )
    }
}
