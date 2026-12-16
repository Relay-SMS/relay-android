/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.relay.sms.data.stickers.STICKER_MMS_TARGET_BYTES
import com.relay.sms.data.stickers.StickerImageFormat
import com.relay.sms.data.stickers.isApng
import com.relay.sms.data.stickers.stickerMmsDownscaleSides
import com.relay.sms.data.stickers.stickerScaledDimensions
import com.relay.sms.data.stickers.stickerSendFileName
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Plain-MMS sticker downscale (Kristin 2026-12-15): a sticker too
 * large for one carrier MMS to a non-Relay person is automatically
 * shrunk instead of refused — no prompt, no can't-send friction.
 *
 * The derived image is always a transparent PNG (never JPEG, which
 * would flatten the alpha the import check verified; never WebP,
 * which non-Relay MMS apps may not render). Animated stickers
 * contribute their first frame, exactly like the ordinary plain
 * send. Dimensions step down the pure ladder in
 * [stickerMmsDownscaleSides] until the PNG fits
 * the dynamic target (256 KiB at the 280 KiB fallback budget,
 * up to 576 KiB); PNG is lossless, so resolution is the quality
 * knob. Relay-to-Relay sends never come here — the original still
 * travels untouched or chunked.
 *
 * Derived files are cached under [cacheDir] keyed by a hash of the
 * source bytes, so re-sending the same large sticker is instant.
 * Every Bitmap call is guarded end to end (the `Options`
 * constructor itself throws on plain JVM); null means the sticker
 * truly could not be decoded, the only honest failure left.
 */
internal fun downscaleStickerForMms(
    sourceBytes: ByteArray,
    format: StickerImageFormat,
    fileName: String,
    cacheDir: File,
    targetBytes: Long = STICKER_MMS_TARGET_BYTES,
): File? = runCatching {
    cacheDir.mkdirs()
    val stem = stickerSendFileName(fileName, forcePng = true).removeSuffix(".png")
    // The target rides in the cache name: a PNG derived for a
    // 256 KiB fallback budget must not serve a 576 KiB carrier
    // budget (needless quality loss), nor the reverse.
    val cached = File(
        cacheDir,
        "$stem-${sourceHash(sourceBytes)}-${targetBytes / 1024}k.png",
    )
    if (cached.isFile && cached.length() in 1..targetBytes) {
        return@runCatching cached
    }
    val (bitmap, frameBytes) = firstFrameBitmap(sourceBytes, format)
        ?: return@runCatching null
    try {
        val png = encodeUnderTarget(bitmap, frameBytes, targetBytes)
            ?: return@runCatching null
        writeAtomically(cached, png)
    } finally {
        bitmap.recycle()
    }
}.getOrNull()

/** Short content hash naming the cached derived PNG. */
private fun sourceHash(sourceBytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(sourceBytes)
        .take(8).joinToString("") { "%02x".format(it) }

/**
 * The sticker's first frame as an ARGB bitmap, sampled so the
 * longest side is at most 512px (stickers import at that spec;
 * a desktop-local file may exceed it). Null when undecodable.
 */
private fun firstFrameBitmap(
    sourceBytes: ByteArray,
    format: StickerImageFormat,
): Pair<Bitmap, Long>? {
    val frameBytes = when {
        format == StickerImageFormat.TGS -> tgsFirstFramePng(sourceBytes)
        isApng(sourceBytes) -> apngFirstFramePng(sourceBytes)
        else -> sourceBytes
    } ?: return null
    val bitmap = decodeSampled(frameBytes) ?: return null
    // The ladder predicts from the frame's encoded size: an
    // animated original can be small while its first-frame PNG
    // is the thing over the cap.
    return bitmap to maxOf(frameBytes.size, sourceBytes.size).toLong()
}

private fun decodeSampled(bytes: ByteArray): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 512 ||
        bounds.outHeight / (sample * 2) >= 512
    ) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()?.apply { setHasAlpha(true) }
}.getOrNull()

/**
 * Encodes [bitmap] as transparent PNG at each ladder step until it
 * fits the target. The first step is the byte-ratio prediction, so
 * most stickers encode once; the ladder ends at 64px, far under
 * the target for any real sticker.
 */
private fun encodeUnderTarget(
    bitmap: Bitmap,
    sourceBytes: Long,
    targetBytes: Long,
): ByteArray? {
    val sides = stickerMmsDownscaleSides(
        bitmap.width,
        bitmap.height,
        sourceBytes,
        targetBytes,
    )
    for (side in sides) {
        val png = encodeAtSide(bitmap, side)
        if (png != null && png.size.toLong() <= targetBytes) {
            return png
        }
    }
    return null
}

/** Transparent PNG of [bitmap] scaled to longest side [side]; null on failure. */
private fun encodeAtSide(bitmap: Bitmap, side: Int): ByteArray? {
    val dims = stickerScaledDimensions(bitmap.width, bitmap.height, side)
        ?: return null
    val scaled = if (dims.first == bitmap.width && dims.second == bitmap.height) {
        bitmap
    } else {
        runCatching {
            Bitmap.createScaledBitmap(bitmap, dims.first, dims.second, true)
        }.getOrNull() ?: return null
    }
    try {
        scaled.setHasAlpha(true)
        return runCatching {
            val out = ByteArrayOutputStream()
            check(scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                "PNG compress failed"
            }
            out.toByteArray()
        }.getOrNull()
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}

/** Writes via a temp sibling + rename; the cached file, or null. */
private fun writeAtomically(target: File, bytes: ByteArray): File? = runCatching {
    val temp = File(target.parentFile, target.name + ".tmp")
    temp.outputStream().use { it.write(bytes) }
    if (!temp.renameTo(target)) {
        temp.copyTo(target, overwrite = true)
        runCatching { temp.delete() }
    }
    target.takeIf { it.isFile && it.length() == bytes.size.toLong() }
}.getOrNull()
