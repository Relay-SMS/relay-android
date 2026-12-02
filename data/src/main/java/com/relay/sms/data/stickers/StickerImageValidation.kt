/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.data.media.probePngDimensions
import com.relay.sms.data.media.probeWebpDimensions
import java.io.ByteArrayInputStream

/**
 * Round A — pure-JVM validation of one sticker image's bytes.
 *
 * Runs at import (every sticker, every path) AND the send path
 * re-checks the staged file's size against the MMS cap. The
 * transparency rule exists because of the desktop sticker
 * blue-background regression: a non-transparent sticker must be
 * rejected at import, not discovered in a thread.
 *
 * Two layers, deliberately split:
 * - [validateStickerImage] (here, pure JVM, unit-tested): format,
 *   size, dimensions, and the HEADER alpha signal — a PNG whose
 *   IHDR colour type carries no alpha channel (types 0/2/3 without
 *   a tRNS chunk) and a WebP whose VP8X/VP8L header carries no
 *   alpha flag are rejected without decoding a pixel. Lossy VP8
 *   (`VP8 ` chunk) has no alpha at all and is always rejected.
 * - The device-side pixel scan
 *   ([com.relay.sms.stickers.hasTransparentPixel], app module):
 *   a file can carry an alpha channel yet be fully opaque (e.g. a
 *   photo flattened onto white). The importer runs that scan too
 *   when a `BitmapFactory` is available; the header check is the
 *   floor that also holds on plain JVM.
 */
sealed interface StickerImageError {
    data object UnsupportedFormat : StickerImageError
    data object TooLarge : StickerImageError
    data object BadDimensions : StickerImageError
    data object NotTransparent : StickerImageError
    data object Unreadable : StickerImageError

    /**
     * An animated sticker (WebP / APNG) that is over the byte cap or
     * not 512px: resizing it would flatten the animation into a
     * still, so it is refused with its own message instead.
     */
    data object AnimatedNeedsResize : StickerImageError
}

/** The detected format of a sticker file, from its magic bytes. */
enum class StickerImageFormat(val extension: String, val mimeType: String) {
    WEBP("webp", "image/webp"),
    PNG("png", "image/png"),

    /** Telegram animated sticker: gzipped Lottie JSON. */
    TGS("tgs", "application/x-tgsticker"),
}

/**
 * Validates one sticker's bytes. Returns the format on success, or
 * the first failing rule (checked in this order: format → size →
 * dimensions → transparency header).
 */
fun validateStickerImage(
    bytes: ByteArray,
    /** Signal imports only: opaque stickers are allowed there (see the importer). */
    allowOpaque: Boolean = false,
): Result<StickerImageFormat, StickerImageError> {
    val format = detectStickerFormat(bytes) ?: return Result.failure(StickerImageError.UnsupportedFormat)
    val error = stickerError(bytes, format, allowOpaque)
    return if (error == null) Result.success(format) else Result.failure(error)
}

/**
 * The failing rule for a sticker whose format is known (checked
 * in this order: size → dimensions → transparency header), or
 * null when the bytes pass every rule.
 */
private fun stickerError(
    bytes: ByteArray,
    format: StickerImageFormat,
    allowOpaque: Boolean,
): StickerImageError? {
    val animated = format == StickerImageFormat.TGS || isAnimatedSticker(bytes)
    if (bytes.size.toLong() > StickerPackLimits.MAX_STICKER_BYTES) {
        return if (animated) StickerImageError.AnimatedNeedsResize else StickerImageError.TooLarge
    }
    val dimensions = when (format) {
        StickerImageFormat.PNG -> probePngDimensions(ByteArrayInputStream(bytes))
        StickerImageFormat.WEBP -> probeWebpDimensions(ByteArrayInputStream(bytes))
        StickerImageFormat.TGS -> parseTelegramSticker(bytes)?.let { it.width to it.height }
    }
    return when {
        dimensions == null -> StickerImageError.Unreadable
        maxOf(dimensions.first, dimensions.second) != StickerPackLimits.STICKER_SIDE_PX ||
            minOf(dimensions.first, dimensions.second) > StickerPackLimits.STICKER_SIDE_PX ->
            if (animated) StickerImageError.AnimatedNeedsResize else StickerImageError.BadDimensions
        // .tgs (Lottie) has no baked-in background to reject, and
        // Signal imports allow opaque stickers; every other path
        // keeps the transparency rule.
        !allowOpaque && format != StickerImageFormat.TGS && !headerHasAlpha(bytes, format) ->
            StickerImageError.NotTransparent
        else -> null
    }
}

/** Detects WebP vs PNG vs .tgs (gzip) from magic bytes; `null` for anything else. */
fun detectStickerFormat(bytes: ByteArray): StickerImageFormat? {
    if (bytes.size >= 12 &&
        bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
        bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
    ) {
        return StickerImageFormat.WEBP
    }
    if (bytes.size >= 8 &&
        bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        )
    ) {
        return StickerImageFormat.PNG
    }
    if (isTelegramStickerBytes(bytes)) return StickerImageFormat.TGS
    return null
}

/**
 * Whether the image's header declares an alpha channel:
 * - PNG: IHDR colour type 4 (grey+alpha) or 6 (RGBA) always; type 3
 *   (palette) only with a tRNS chunk; types 0/2 never.
 * - WebP: VP8X flag bit 4 (alpha), VP8L packed-word alpha bit; lossy
 *   VP8 has no alpha.
 */
fun headerHasAlpha(bytes: ByteArray, format: StickerImageFormat): Boolean = when (format) {
    StickerImageFormat.PNG -> pngHeaderHasAlpha(bytes)
    StickerImageFormat.WEBP -> webpHeaderHasAlpha(bytes)
    // Lottie draws on transparency; there is no alpha header to check.
    StickerImageFormat.TGS -> true
}

private fun pngHeaderHasAlpha(bytes: ByteArray): Boolean {
    // IHDR: signature (8) + length (4) + "IHDR" (4) + width (4) + height (4) + bit depth (1) + colour type (1).
    if (bytes.size < 26) return false
    val colourType = bytes[25].toInt() and 0xFF
    return when (colourType) {
        4, 6 -> true
        3 -> hasPngChunk(bytes, "tRNS")
        else -> false
    }
}

/** Scans the PNG chunk list for a chunk of [type] (tRNS = palette alpha). */
private fun hasPngChunk(bytes: ByteArray, type: String): Boolean {
    var offset = 8
    val wanted = type.toByteArray(Charsets.US_ASCII)
    while (offset + 8 <= bytes.size) {
        val length = ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        if (length < 0 || offset + 8 + length + 4 > bytes.size) return false
        if (bytes.copyOfRange(offset + 4, offset + 8).contentEquals(wanted)) return true
        val chunkType = bytes.copyOfRange(offset + 4, offset + 8).decodeToString()
        offset += 12 + length
        if (chunkType == "IEND") return false
    }
    return false
}

private fun webpHeaderHasAlpha(bytes: ByteArray): Boolean {
    if (bytes.size < 30) return false
    val chunk = bytes.copyOfRange(12, 16).decodeToString()
    return when (chunk) {
        "VP8X" -> {
            // Flags byte at offset 20: bit 4 (0x10) = alpha channel present.
            (bytes[20].toInt() and 0x10) != 0
        }
        "VP8L" -> {
            // Packed word at offset 21: width (14) + height (14) + alpha-used (1) at bit 28.
            val packed = (bytes[21].toInt() and 0xFF) or
                ((bytes[22].toInt() and 0xFF) shl 8) or
                ((bytes[23].toInt() and 0xFF) shl 16) or
                ((bytes[24].toInt() and 0xFF) shl 24)
            ((packed ushr 28) and 0x01) == 1
        }
        // Lossy VP8 has no alpha channel.
        else -> false
    }
}

/** A tiny two-arm Result so callers match on success vs the rule that failed. */
sealed interface Result<out T, out E> {
    data class Success<T>(val value: T) : Result<T, Nothing>
    data class Failure<E>(val error: E) : Result<Nothing, E>

    companion object {
        fun <T> success(value: T): Result<T, Nothing> = Success(value)
        fun <E> failure(error: E): Result<Nothing, E> = Failure(error)
    }
}
