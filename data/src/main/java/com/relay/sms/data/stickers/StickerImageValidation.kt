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
 * Size and dimensions are NOT rejection rules: an animated
 * sticker of any size imports as-is (resizing would flatten it),
 * and a static sticker that is out of spec is normalized by the
 * importer when it can be and imported as-is when it cannot.
 * Only an unsupported format, an unreadable header, or (outside
 * Signal imports) a missing alpha channel rejects a sticker.
 *
 * Two layers, deliberately split:
 * - [validateStickerImage] (here, pure JVM, unit-tested): format,
 *   readable dimensions, and the HEADER alpha signal — a PNG whose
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
    data object NotTransparent : StickerImageError
    data object Unreadable : StickerImageError
}

/** The detected format of a sticker file, from its magic bytes. */
enum class StickerImageFormat(val extension: String, val mimeType: String) {
    WEBP("webp", "image/webp"),
    PNG("png", "image/png"),
    JPEG("jpg", "image/jpeg"),
    GIF("gif", "image/gif"),

    /** Telegram animated sticker: gzipped Lottie JSON. */
    TGS("tgs", "application/x-tgsticker"),
}

/**
 * Validates one sticker's bytes. Returns the format on success, or
 * the first failing rule (checked in this order: format → readable
 * dimensions → transparency header). Neither the byte size nor the
 * pixel dimensions reject: see the file doc.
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
 * in this order: readable dimensions → transparency header), or
 * null when the bytes pass every rule. A header whose dimensions
 * cannot be read (or read as zero) is genuinely unreadable; any
 * readable size, animated or not, passes.
 */
private fun stickerError(
    bytes: ByteArray,
    format: StickerImageFormat,
    allowOpaque: Boolean,
): StickerImageError? {
    val dimensions = stickerDimensions(bytes, format)
    return when {
        dimensions == null || dimensions.first <= 0 || dimensions.second <= 0 ->
            StickerImageError.Unreadable
        // .tgs (Lottie) has no baked-in background to reject, and
        // Signal imports allow opaque stickers; every other path
        // keeps the transparency rule.
        !allowOpaque && format != StickerImageFormat.TGS && !headerHasAlpha(bytes, format) ->
            StickerImageError.NotTransparent
        else -> null
    }
}

/** The pixel dimensions from the header, or null when unreadable. */
fun stickerDimensions(bytes: ByteArray, format: StickerImageFormat): Pair<Int, Int>? =
    when (format) {
        StickerImageFormat.PNG -> probePngDimensions(ByteArrayInputStream(bytes))
        StickerImageFormat.WEBP -> probeWebpDimensions(ByteArrayInputStream(bytes))
        StickerImageFormat.TGS -> parseTelegramSticker(bytes)?.let { it.width to it.height }
        StickerImageFormat.JPEG -> jpegDimensions(bytes)
        StickerImageFormat.GIF -> gifDimensions(bytes)
    }

private fun gifDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 10) return null
    val w = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
    val h = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
    return if (w > 0 && h > 0) w to h else null
}

private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
    var i = 2
    var result: Pair<Int, Int>? = null
    var done = false
    while (!done && i + 9 < bytes.size) {
        val marker = bytes[i + 1].toInt() and 0xFF
        val len = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
        when {
            bytes[i] != 0xFF.toByte() -> i++
            marker == 0xD9 || marker == 0xDA -> done = true
            marker in 0xD0..0xD7 || marker == 0x01 -> i += 2
            len < 2 || i + 2 + len > bytes.size -> done = true
            marker in SOF_MARKERS -> {
                val h = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                val w = ((bytes[i + 7].toInt() and 0xFF) shl 8) or (bytes[i + 8].toInt() and 0xFF)
                result = if (w > 0 && h > 0) w to h else null
                done = true
            }
            else -> i += 2 + len
        }
    }
    return result
}

/** JPEG start-of-frame markers carrying the image dimensions. */
private val SOF_MARKERS = setOf(
    0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
    0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
)

/** Detects WebP vs PNG vs .tgs (gzip) from magic bytes; `null` for anything else. */
fun detectStickerFormat(bytes: ByteArray): StickerImageFormat? = when {
    bytes.size >= 12 &&
        bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
        bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII)) ->
        StickerImageFormat.WEBP
    bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
    ) -> StickerImageFormat.PNG
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> StickerImageFormat.JPEG
    bytes.size >= 6 && bytes.copyOfRange(0, 6).decodeToString() in setOf("GIF87a", "GIF89a") ->
        StickerImageFormat.GIF
    isTelegramStickerBytes(bytes) -> StickerImageFormat.TGS
    else -> null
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
    StickerImageFormat.JPEG -> false
    StickerImageFormat.GIF -> bytes.indices.any { i ->
        i + 3 < bytes.size && bytes[i] == 0x21.toByte() && bytes[i + 1] == 0xF9.toByte() &&
            (bytes[i + 3].toInt() and 0x01) != 0
    }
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
