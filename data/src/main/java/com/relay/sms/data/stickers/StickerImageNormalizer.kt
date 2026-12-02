/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Sticker import normalization — a sticker that fails validation only
 * because of its size never has to be rejected: any PNG or WebP is
 * scaled so its longest side is exactly 512px (aspect ratio kept,
 * the other side at most 512px) and re-encoded as WebP until it fits
 * under 300 KB. A 512px PNG over the cap is re-encoded, not resized;
 * a smaller image is scaled up. The 512px / 300 KB spec itself is
 * unchanged — this normalizes TO it, never relaxes it — and
 * transparency is still enforced by the validator on the normalized
 * bytes, so an opaque image is still rejected.
 *
 * Every Bitmap call is guarded end to end: on plain JVM the
 * android.graphics stubs throw (even `BitmapFactory.Options()`), so
 * any failure returns null and the importer keeps the original
 * rejection. The actual resize can only be proven on a device.
 */
object StickerImageNormalizer {

    /** Normalized sticker bytes (always WebP) and their format. */
    data class NormalizedSticker(
        val bytes: ByteArray,
        val format: StickerImageFormat,
    )

    /** Normalizes [bytes] to the sticker spec, or null when it cannot be done. */
    fun normalize(bytes: ByteArray): NormalizedSticker? =
        runCatching { normalizeInternal(bytes) }.getOrNull()

    private fun normalizeInternal(bytes: ByteArray): NormalizedSticker? {
        val bounds = decodeBounds(bytes) ?: return null
        val target = targetDimensions(bounds.outWidth, bounds.outHeight) ?: return null
        val scaled = decodeAndScale(bytes, bounds.outWidth, bounds.outHeight, target.first, target.second)
            ?: return null
        return encodeUnderCap(scaled).also { scaled.recycle() }
    }

    /** Reads the image dimensions without decoding a pixel; null when unreadable. */
    private fun decodeBounds(bytes: ByteArray): BitmapFactory.Options? =
        runCatching {
            BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { opts ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
        }.getOrNull()

    /** The 512px target dimensions for a source size, preserving aspect ratio. */
    private fun targetDimensions(srcWidth: Int, srcHeight: Int): Pair<Int, Int>? {
        if (srcWidth <= 0 || srcHeight <= 0) return null
        val scale = StickerPackLimits.STICKER_SIDE_PX.toFloat() / max(srcWidth, srcHeight)
        return max(1, (srcWidth * scale).roundToInt()) to max(1, (srcHeight * scale).roundToInt())
    }

    /** Decodes [bytes] (sampled down for huge sources) and scales it to the target size. */
    private fun decodeAndScale(
        bytes: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        val decoded = decodeSampled(bytes, srcWidth, srcHeight, targetWidth, targetHeight) ?: return null
        if (decoded.width == targetWidth && decoded.height == targetHeight) return decoded
        val scaled = runCatching { Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true) }.getOrNull()
        if (scaled != null && scaled !== decoded) decoded.recycle()
        if (scaled == null) decoded.recycle()
        return scaled
    }

    /**
     * Decodes with a power-of-two sample size so a huge source (a
     * camera photo) never materializes at full resolution — the
     * decoded bitmap stays at or above the target size, so the final
     * scale is a downscale.
     */
    private fun decodeSampled(
        bytes: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        var sampleSize = 1
        while (srcWidth / (sampleSize * 2) >= targetWidth && srcHeight / (sampleSize * 2) >= targetHeight) {
            sampleSize *= 2
        }
        return runCatching {
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }.let { opts -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
        }.getOrNull()
    }

    /**
     * Encodes as WebP (lossy, alpha preserved), stepping the quality
     * down until the bytes fit under the cap. Returns null when even
     * the lowest quality is still too big.
     */
    private fun encodeUnderCap(bitmap: Bitmap): NormalizedSticker? {
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        for (quality in intArrayOf(90, 70, 50, 30)) {
            val candidate = encodeOnce(bitmap, format, quality) ?: continue
            if (candidate.size.toLong() <= StickerPackLimits.MAX_STICKER_BYTES) {
                return NormalizedSticker(candidate, StickerImageFormat.WEBP)
            }
        }
        return null
    }

    private fun encodeOnce(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray? =
        runCatching {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(format, quality, out)
            if (ok) out.toByteArray() else null
        }.getOrNull()
}
