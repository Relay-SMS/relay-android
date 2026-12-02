/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import com.relay.sms.data.stickers.StickerImageFormat
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.data.stickers.StickerSendPlan
import com.relay.sms.data.stickers.decideStickerSend
import com.relay.sms.data.stickers.detectStickerFormat
import com.relay.sms.data.stickers.stickerSendFileName
import com.relay.sms.domain.stickers.StickerPackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Round A — send-time resolution of ONE custom-pack sticker to a
 * `content://` URI the MMS send path can read.
 *
 * The staged file ALWAYS lives in `cacheDir/mms_outgoing/` with a
 * `sticker-` name (the same shape as [stickerSendUri] for the
 * built-in Twemoji): the staging copy in `ThreadViewModel` keeps
 * the prefix only when the source display name starts with it, and
 * the pack file itself is named `0.webp` — so the pack file is
 * never handed to the send path directly.
 *
 * - Plain MMS: a WebP sticker is converted to PNG at send time
 *   (carriers expect `image/png`; non-Relay apps may not render
 *   WebP in MMS). A PNG is copied as-is. The conversion decodes at
 *   most 512px and re-encodes losslessly — the transparency the
 *   import check verified survives (PNG keeps the alpha channel;
 *   the JPEG compressor in `onAttachmentPicked` is skipped for
 *   `sticker-` files for the same reason).
 * - E2E (Relay-to-Relay): the ORIGINAL file is staged untouched —
 *   WebP or PNG — and the existing E2E media path encrypts it
 *   per-file (AES-256-GCM, format-agnostic).
 * - A sticker over the 280 KB MMS cap is refused ([TooLarge]):
 *   never JPEG-compressed, never silently shrunk.
 * - No pack offer rides on a single send in v1.
 */
suspend fun customStickerSendUri(
    context: Context,
    packId: String,
    item: StickerPackItem,
    encrypted: Boolean,
    /** Notes save stickers into the note, never as MMS: no MMS cap there. */
    enforceMmsCap: Boolean = true,
): CustomStickerSendResult = withContext(Dispatchers.IO) {
    val source = StickerPackFiles.stickerFile(context, packId, item.file)
    if (!source.exists() || source.length() == 0L) return@withContext CustomStickerSendResult.Failed
    val header = runCatching {
        source.inputStream().use { input ->
            val buffer = ByteArray(32)
            val read = input.read(buffer)
            if (read < 0) ByteArray(0) else buffer.copyOf(read)
        }
    }.getOrNull()
    // Only WebP/PNG ever land in a pack dir (import validation); an
    // unreadable or foreign header fails the send instead of guessing.
    val format = header?.let { detectStickerFormat(it) }
        ?: return@withContext CustomStickerSendResult.Failed
    val sizeForCap = if (enforceMmsCap) source.length() else 0L
    when (decideStickerSend(format, encrypted, sizeForCap, item.file)) {
        StickerSendPlan.RefusedTooLarge -> CustomStickerSendResult.TooLarge
        is StickerSendPlan.SendAsPng -> {
            val target = File(
                File(context.cacheDir, "mms_outgoing").apply { mkdirs() },
                stickerSendFileName(item.file, forcePng = true),
            )
            val ok = if (format == StickerImageFormat.WEBP) {
                convertWebpToPng(source, target)
            } else {
                runCatching {
                    source.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                }.getOrDefault(false)
            }
            if (!ok) return@withContext CustomStickerSendResult.Failed
            CustomStickerSendResult.Ready(
                uri = fileProviderUri(context, target),
                mimeType = "image/png",
            )
        }
        is StickerSendPlan.SendOriginal -> {
            val target = File(
                File(context.cacheDir, "mms_outgoing").apply { mkdirs() },
                stickerSendFileName(item.file),
            )
            val ok = runCatching {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                true
            }.getOrDefault(false)
            if (!ok) return@withContext CustomStickerSendResult.Failed
            CustomStickerSendResult.Ready(
                uri = fileProviderUri(context, target),
                mimeType = format.mimeType,
            )
        }
    }
}

private fun fileProviderUri(context: Context, file: File): Uri =
    runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrElse { Uri.fromFile(file) }

/**
 * Decodes a WebP sticker and re-encodes it as PNG. Every allocation
 * is under `runCatching` — including the `BitmapFactory.Options`
 * construction, which throws `Stub!` on plain JVM (AGENTS.md).
 * `false` on any failure; the caller reports the send as failed
 * instead of sending a half-written file.
 */
private fun convertWebpToPng(source: File, target: File): Boolean = runCatching {
    val bitmap = decodeStickerBitmap(source) ?: return@runCatching false
    try {
        target.outputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG compress failed" }
        }
        true
    } finally {
        bitmap.recycle()
    }
}.onFailure {
    runCatching { target.delete() }
}.getOrDefault(false)

private fun decodeStickerBitmap(source: File): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeFile(source.absolutePath, bounds) }
    val opts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
    }
    runCatching { BitmapFactory.decodeFile(source.absolutePath, opts) }.getOrNull()
}.getOrNull()

/** Stickers are ≤512px by import, so this is normally 1; a defensive downscale only. */
private fun sampleSizeFor(width: Int, height: Int): Int {
    var sample = 1
    var w = maxOf(width, 1)
    var h = maxOf(height, 1)
    while (w > 512 || h > 512) {
        sample *= 2
        w /= 2
        h /= 2
    }
    return sample
}

/**
 * Device-side transparency scan, used by the importer when a
 * `BitmapFactory` is available: true when at least one pixel is not
 * fully opaque. A file can carry an alpha channel yet be fully
 * opaque (a photo flattened onto white) — the header check alone
 * cannot catch that; this scan is the second layer. `false` on any
 * decode failure (an undecodable file is rejected, never trusted).
 * Guarded end to end: the `Options` constructor itself throws on
 * plain JVM, so this must never run in a unit test.
 */
fun hasTransparentPixel(file: File): Boolean = runCatching {
    val bitmap = decodeStickerBitmap(file) ?: return@runCatching false
    try {
        val width = bitmap.width
        val height = bitmap.height
        // Corners + centre + a coarse grid: a sticker's transparent
        // margin is at the edges, so corners decide most files fast.
        val stepX = maxOf(1, width / 16)
        val stepY = maxOf(1, height / 16)
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                if ((bitmap.getPixel(x, y) ushr 24) < 0xFF) return@runCatching true
                x += stepX
            }
            y += stepY
        }
        false
    } finally {
        bitmap.recycle()
    }
}.getOrDefault(false)
