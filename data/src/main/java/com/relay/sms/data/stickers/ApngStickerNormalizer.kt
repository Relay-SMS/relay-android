/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * APNG sticker normalization: an oversized APNG (a 1.8 MB animated
 * PNG is common in the wild) is converted to an animated WebP at
 * the sticker spec instead of importing at full weight.
 *
 * Android encodes only static WebP, so each APNG frame is
 * composited onto the full canvas (dispose/blend honoured),
 * encoded as a static WebP, and the frame bitstreams are muxed
 * into one animated WebP by [muxAnimatedWebp]. Transparency and
 * animation are preserved; the canvas is scaled to a 512px longest
 * side, stepping down further (and from lossless to lossy) until
 * the result fits under 300 KB. The smallest candidate wins, and
 * only when it is actually smaller than the original — otherwise
 * null, and the importer keeps the original APNG untouched.
 * Animated WebP and .tgs sources are not converted here: their
 * frames cannot be decoded frame-by-frame with platform APIs.
 *
 * Every Bitmap call is guarded end to end: on plain JVM the
 * android.graphics stubs throw, so any failure returns null. The
 * actual conversion can only be proven on a device.
 */
object ApngStickerNormalizer {

    /**
     * Converts an oversized APNG to animated WebP, or null when it
     * cannot help. [maxBytes] defaults to the 300 KB import cap;
     * the encrypted single-MMS shrink passes the smaller MMS
     * target so the result fits one carrier MMS.
     */
    fun normalize(
        bytes: ByteArray,
        maxBytes: Long = StickerPackLimits.MAX_STICKER_BYTES,
    ): StickerImageNormalizer.NormalizedSticker? =
        runCatching { normalizeInternal(bytes, maxBytes) }.getOrNull()

    private fun normalizeInternal(
        bytes: ByteArray,
        maxBytes: Long,
    ): StickerImageNormalizer.NormalizedSticker? {
        val animation = parseApng(bytes)
            ?.takeIf { it.frames.size in 2..MAX_FRAMES }
        val best = animation?.let { smallestCandidate(it, maxBytes) }
        return best
            ?.takeIf { it.size < bytes.size }
            ?.let { StickerImageNormalizer.NormalizedSticker(it, StickerImageFormat.WEBP) }
    }

    /** The first candidate under [maxBytes], else the smallest one produced. */
    private fun smallestCandidate(animation: ApngAnimation, maxBytes: Long): ByteArray? {
        val longest = max(animation.width, animation.height)
        var best: ByteArray? = null
        for (side in SIDE_LADDER) {
            if (side > minOf(StickerPackLimits.STICKER_SIDE_PX, longest)) continue
            for (quality in QUALITY_LADDER) {
                val candidate = convert(animation, side, quality) ?: continue
                if (best == null || candidate.size < best.size) best = candidate
                if (candidate.size.toLong() <= maxBytes) return candidate
            }
        }
        return best
    }

    /**
     * Composites every frame at [side]px longest side, encodes each
     * composited canvas as a static WebP ([quality] 100 = lossless)
     * and muxes the frames. Null when any frame fails to decode or
     * encode.
     */
    private fun convert(animation: ApngAnimation, side: Int, quality: Int): ByteArray? {
        val scale = side.toFloat() / max(animation.width, animation.height)
        val targetWidth = max(1, (animation.width * scale).roundToInt())
        val targetHeight = max(1, (animation.height * scale).roundToInt())
        val canvasBitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        try {
            val frames = compositeFrames(animation, canvasBitmap, scale, quality) ?: return null
            return muxAnimatedWebp(targetWidth, targetHeight, animation.loopCount, frames)
        } finally {
            canvasBitmap.recycle()
        }
    }

    /** Walks the APNG frames over [canvasBitmap], encoding each composited state. */
    private fun compositeFrames(
        animation: ApngAnimation,
        canvasBitmap: Bitmap,
        scale: Float,
        quality: Int,
    ): List<WebpMuxFrame>? {
        val canvas = Canvas(canvasBitmap)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val frames = mutableListOf<WebpMuxFrame>()
        for (frame in animation.frames) {
            val snapshot = if (frame.disposeOp == ApngDisposeOp.PREVIOUS) {
                canvasBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                null
            }
            if (!drawFrame(canvas, frame, scale, paint)) {
                snapshot?.recycle()
                return null
            }
            val encoded = encodeWebp(canvasBitmap, quality)
            if (encoded == null) {
                snapshot?.recycle()
                return null
            }
            frames += WebpMuxFrame(
                staticWebpBytes = encoded,
                x = 0,
                y = 0,
                width = canvasBitmap.width,
                height = canvasBitmap.height,
                delayMs = frame.delayMs,
                disposeToBackground = true,
                blendOver = false,
            )
            applyDispose(canvas, canvasBitmap, frame, scale, snapshot)
        }
        return frames
    }

    /** Draws one APNG frame rectangle onto the canvas, honouring its blend op. */
    private fun drawFrame(canvas: Canvas, frame: ApngFrame, scale: Float, paint: Paint): Boolean {
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(frame.pngBytes, 0, frame.pngBytes.size)
        }.getOrNull() ?: return false
        try {
            val dest = scaledRect(frame, scale, canvas.width, canvas.height)
            if (frame.blendOp == ApngBlendOp.SOURCE) {
                canvas.save()
                canvas.clipRect(dest)
                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                canvas.restore()
            }
            canvas.drawBitmap(bitmap, null, dest, paint)
            return true
        } finally {
            bitmap.recycle()
        }
    }

    /** Clears or restores the frame rectangle after display, per its dispose op. */
    private fun applyDispose(
        canvas: Canvas,
        canvasBitmap: Bitmap,
        frame: ApngFrame,
        scale: Float,
        snapshot: Bitmap?,
    ) {
        when (frame.disposeOp) {
            ApngDisposeOp.NONE -> Unit
            ApngDisposeOp.BACKGROUND -> {
                canvas.save()
                canvas.clipRect(scaledRect(frame, scale, canvasBitmap.width, canvasBitmap.height))
                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                canvas.restore()
            }
            ApngDisposeOp.PREVIOUS -> {
                if (snapshot != null) {
                    canvas.drawBitmap(snapshot, 0f, 0f, null)
                    snapshot.recycle()
                }
            }
        }
    }

    /** The frame rectangle scaled to the target canvas, clamped inside it. */
    private fun scaledRect(frame: ApngFrame, scale: Float, canvasWidth: Int, canvasHeight: Int): Rect {
        val left = (frame.x * scale).roundToInt().coerceIn(0, canvasWidth - 1)
        val top = (frame.y * scale).roundToInt().coerceIn(0, canvasHeight - 1)
        val right = ((frame.x + frame.width) * scale).roundToInt().coerceIn(left + 1, canvasWidth)
        val bottom = ((frame.y + frame.height) * scale).roundToInt().coerceIn(top + 1, canvasHeight)
        return Rect(left, top, right, bottom)
    }

    /**
     * Encodes [bitmap] as a static WebP: lossless at quality 100
     * (alpha preserved exactly), lossy below it (alpha kept in the
     * `ALPH` chunk the muxer carries over).
     */
    private fun encodeWebp(bitmap: Bitmap, quality: Int): ByteArray? {
        val format = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && quality >= 100 ->
                Bitmap.CompressFormat.WEBP_LOSSLESS
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                Bitmap.CompressFormat.WEBP_LOSSY
            else ->
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
        }
        return runCatching {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(format, quality, out)) out.toByteArray() else null
        }.getOrNull()
    }

    /** Longest-side steps, largest first; the first that fits wins. */
    private val SIDE_LADDER = intArrayOf(512, 448, 384, 320, 256, 192)

    /** Encode qualities per side: lossless first, then lossy steps. */
    private val QUALITY_LADDER = intArrayOf(100, 80, 60)

    /** Frame-count guard: a sticker animation beyond this stays as-is. */
    private const val MAX_FRAMES = 200
}
