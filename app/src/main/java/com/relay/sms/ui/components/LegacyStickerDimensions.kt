/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.data.media.probePngDimensions
import com.relay.sms.data.media.probeWebpDimensions
import com.relay.sms.domain.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Kristin 2026-12-16 — an old sticker in Michelle's thread (Nov 12)
 * rendered as a huge boxed/cropped emoji, while fresh sticker sends
 * still render bare. The difference is metadata, not bytes: fresh
 * sends carry the `sticker-` filename marker (kept on the staged
 * copy since round 33), but older rows were stored under a generated
 * name with the marker stripped, and incoming/older MMS rows often
 * carry no width/height at all. With neither signal the tile fell
 * through to the photo path — the uniform 240×325 cover tile with
 * [androidx.compose.ui.layout.ContentScale.Crop] — which zooms a
 * square transparent sticker and cuts its edges off.
 *
 * The gallery already recovers the missing dimensions by probing
 * the image header (see `MediaGalleryViewModel`); the thread tile
 * never did. This file is that probe for the thread: header-only
 * PNG/WebP dimensions from the local file, a `content://` URI, an
 * override model's bytes, or — when the local copy was pruned —
 * the system MMS store part (the same fallback the tile already
 * resolves for painting). A probed sticker-shaped raster (PNG/WebP
 * no larger than the 512px sticker side) then renders through the
 * bare Fit sticker path, transparency and aspect intact.
 */

/** Both stored dimensions when present and positive, else null. Pure. */
private fun validDimensions(widthPx: Int?, heightPx: Int?): Pair<Int, Int>? {
    val width = widthPx ?: return null
    val height = heightPx ?: return null
    return if (width > 0 && height > 0) width to height else null
}

/**
 * Whether [attachment] needs the header probe before the tile can
 * tell a sticker from a photo: a PNG/WebP whose stored dimensions
 * are missing/invalid and whose name carries no sticker marker.
 * Known dimensions, a marker name, a Telegram sticker, and every
 * other format (JPEG photos included) never probe. Pure.
 */
internal fun Attachment.needsStickerDimensionProbe(): Boolean {
    if (isTelegramSticker()) return false
    if (fileName?.contains("sticker", ignoreCase = true) == true) return false
    if (validDimensions(width, height) != null) return false
    return mimeType.equals("image/png", ignoreCase = true) ||
        mimeType.equals("image/webp", ignoreCase = true)
}

/** The attachment with probed dimensions filled in (itself when there are none). */
internal fun Attachment.withProbedDimensions(
    probed: ProbedImageDimensions?,
): Attachment =
    if (probed == null) this else copy(width = probed.width, height = probed.height)

/**
 * Tile height for a lone sticker at [MEDIA_IMAGE_WIDTH]: its real
 * aspect, capped at the square sticker box so a portrait sticker
 * cannot swallow the thread, floored so a panorama keeps a usable
 * tile. Unknown dimensions keep the square box. Square stickers
 * (the common case) are unchanged at 240dp. Pure, unit-tested.
 */
internal fun stickerTileHeight(widthPx: Int?, heightPx: Int?): Dp {
    val dimensions = validDimensions(widthPx, heightPx) ?: return MEDIA_IMAGE_WIDTH
    val aspectHeight = MEDIA_IMAGE_WIDTH * (dimensions.second.toFloat() / dimensions.first.toFloat())
    return aspectHeight.coerceIn(80.dp, MEDIA_IMAGE_WIDTH)
}

/**
 * Process-wide probe results, so a tile remounting on scroll
 * neither re-reads the header nor flashes the photo tile before
 * the sticker shape is known again. Keyed by attachment identity
 * + source, like the tile cache keys.
 *
 * Readable dimensions live in [probedDimensionCache]; a separate
 * attempted set records misses. ConcurrentHashMap rejects null
 * values, and caching a null miss crashed scrolling an old
 * thread at the first unreadable legacy image (2026-12-17).
 */
private val probedDimensionCache =
    ConcurrentHashMap<String, ProbedImageDimensions>()
private val probedDimensionAttempts =
    ConcurrentHashMap.newKeySet<String>()

private fun probeCacheKey(attachment: Attachment): String =
    "${attachment.id}:${attachment.localUri}:${attachment.sizeBytes}:" +
        "${attachment.mmsSystemId}"

/** The cached probe for [attachment], or null when unreadable/not run. */
internal fun cachedProbedDimensions(
    attachment: Attachment,
): ProbedImageDimensions? = probedDimensionCache[probeCacheKey(attachment)]

/** Whether the probe already ran for [attachment] (hit or miss). */
internal fun hasProbedDimensions(attachment: Attachment): Boolean =
    probedDimensionAttempts.contains(probeCacheKey(attachment))

/** Records a probe outcome, including an unreadable-image miss. */
internal fun cacheProbedDimensions(
    attachment: Attachment,
    probed: ProbedImageDimensions?,
) {
    val key = probeCacheKey(attachment)
    if (probed == null) {
        probedDimensionCache.remove(key)
    } else {
        probedDimensionCache[key] = probed
    }
    probedDimensionAttempts.add(key)
}

/**
 * Probes [attachment]'s header dimensions, consulting and filling
 * the cache. Blocking I/O (file/provider header read, possibly the
 * system-store part query) — call off the main thread. Never
 * throws: unreadable bytes are "dimensions unknown", and the tile
 * keeps its photo rendering.
 *
 * [modelOverride] is the decrypted-bytes model (notes / encrypted
 * media) when the caller overrides the model; those bytes are
 * probed directly and the stored URI — ciphertext — is never read.
 */
internal fun probeStickerDimensions(
    context: Context,
    attachment: Attachment,
    modelOverride: Any?,
    hasOverride: Boolean,
): ProbedImageDimensions? {
    if (hasProbedDimensions(attachment)) {
        return cachedProbedDimensions(attachment)
    }
    val probed = runCatching {
        when {
            hasOverride -> probeOverrideModel(attachment, modelOverride)
            else -> probeLocalBytes(context, attachment)
                ?: probeSystemStoreBytes(context, attachment)
        }
    }.getOrNull()
    cacheProbedDimensions(attachment, probed)
    return probed
}

/**
 * The tile's probe state: probed dimensions (null until/unless
 * readable) and whether the probe is still pending. While
 * pending the tile reserves the square sticker box and paints
 * nothing — never a cropped photo first. Cached results seed
 * the state, so a scroll remount neither re-probes nor flashes.
 * [enabled] is false for grouped members (the stack tile is
 * uniform by design) and while an override model's bytes have
 * not landed. [onSystemPart] receives the system-store part the
 * probe read from, so painting reuses it.
 */
@Composable
internal fun rememberProbedStickerDimensions(
    attachment: Attachment,
    modelOverride: Any?,
    hasOverride: Boolean,
    enabled: Boolean,
    onSystemPart: (Uri) -> Unit,
): Pair<ProbedImageDimensions?, Boolean> {
    val context = LocalContext.current
    val needsProbe = enabled && attachment.needsStickerDimensionProbe()
    var probedDimensions by remember(attachment.id, attachment.localUri) {
        mutableStateOf(cachedProbedDimensions(attachment))
    }
    var probeDone by remember(attachment.id, attachment.localUri) {
        mutableStateOf(hasProbedDimensions(attachment))
    }
    LaunchedEffect(attachment.id, attachment.localUri, needsProbe, modelOverride != null) {
        if (!needsProbe || probeDone) return@LaunchedEffect
        val probed = withContext(Dispatchers.IO) {
            probeStickerDimensions(context, attachment, modelOverride, hasOverride)
        }
        probedDimensions = probed
        probeDone = true
        probed?.systemPartUri?.let(onSystemPart)
    }
    return probedDimensions to (needsProbe && !probeDone)
}

/**
 * Tile height with the legacy probe in play: the square sticker
 * box while probing, the sticker's real aspect for a lone
 * sticker, else the established photo/GIF tile height. Pure.
 */
@Suppress("LongParameterList")
internal fun imagePreviewTileHeightWithProbe(
    probePending: Boolean,
    isStickerCandidate: Boolean,
    uniformTile: Boolean,
    uniformTileHeight: Dp,
    isGif: Boolean,
    naturalAspect: Boolean,
    attachment: Attachment,
    loadedGifSize: Pair<Int, Int>?,
): Dp = when {
    probePending -> MEDIA_IMAGE_WIDTH
    isStickerCandidate && !uniformTile && !naturalAspect ->
        stickerTileHeight(attachment.width, attachment.height)
    else -> imagePreviewTileHeight(
        uniformTile,
        uniformTileHeight,
        isGif,
        naturalAspect,
        attachment,
        loadedGifSize,
    )
}

/** Header dimensions from an override model (bytes, file, or path), or null. */
private fun probeOverrideModel(
    attachment: Attachment,
    modelOverride: Any?,
): ProbedImageDimensions? {
    val dimensions = when (modelOverride) {
        is ByteArray -> ByteArrayInputStream(modelOverride).use {
            probeHeader(attachment, it)
        }
        is File -> runCatching {
            modelOverride.inputStream().use { probeHeader(attachment, it) }
        }.getOrNull()
        is String -> runCatching {
            File(modelOverride).inputStream().use { probeHeader(attachment, it) }
        }.getOrNull()
        else -> null
    }
    return dimensions?.let { ProbedImageDimensions(it.first, it.second) }
}

/** Header dimensions from the attachment's own file / content URI, or null. */
private fun probeLocalBytes(
    context: Context,
    attachment: Attachment,
): ProbedImageDimensions? {
    val uri = attachment.localUri
    if (uri.isBlank()) return null
    val dimensions = runCatching {
        if (uri.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(uri))
                ?.use { probeHeader(attachment, it) }
        } else {
            File(uri).inputStream().use { probeHeader(attachment, it) }
        }
    }.getOrNull()
    return dimensions?.let { ProbedImageDimensions(it.first, it.second) }
}

/**
 * Header dimensions from the system MMS store part — the pruned
 * local copy's surviving bytes. The resolved part URI rides along
 * so the tile paints from it without resolving twice.
 */
private fun probeSystemStoreBytes(
    context: Context,
    attachment: Attachment,
): ProbedImageDimensions? {
    val partUri = resolveSystemMmsPartUri(context, attachment) ?: return null
    val dimensions = runCatching {
        context.contentResolver.openInputStream(partUri)
            ?.use { probeHeader(attachment, it) }
    }.getOrNull() ?: return null
    return ProbedImageDimensions(dimensions.first, dimensions.second, partUri)
}

/** PNG/WebP header dimensions from [input], or null for anything else. */
private fun probeHeader(
    attachment: Attachment,
    input: InputStream,
): Pair<Int, Int>? = when {
    attachment.mimeType.equals("image/png", ignoreCase = true) ->
        probePngDimensions(input)
    attachment.mimeType.equals("image/webp", ignoreCase = true) ->
        probeWebpDimensions(input)
    else -> null
}
