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
import com.relay.sms.data.mms.CarrierMmsLimit
import com.relay.sms.data.stickers.StickerImageFormat
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.data.stickers.StickerSendPlan
import com.relay.sms.data.stickers.decideStickerSend
import com.relay.sms.data.stickers.detectStickerFormat
import com.relay.sms.data.stickers.isApng
import com.relay.sms.data.stickers.stickerMmsTargetBytes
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
 * `sticker-` name (the built-in Relay Mix stickers stage
 * through here too, as the synthetic pack): the staging copy
 * in `ThreadViewModel` keeps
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
 * - Animated stickers (animated WebP, APNG, Telegram .tgs) send
 *   their first frame as PNG on plain MMS; the animation itself
 *   only travels Relay-to-Relay.
 * - E2E (Relay-to-Relay): the ORIGINAL file is staged untouched —
 *   WebP, PNG/APNG or .tgs — and the existing E2E media path
 *   encrypts it per-file (AES-256-GCM, format-agnostic). Notes
 *   keep the original too (no MMS cap there).
 * - A plain-MMS sticker over the dynamic MMS budget is automatically
 *   downscaled to a transparent PNG under the cap
 *   ([downscaleStickerForMms]) — no can't-send friction. An
 *   encrypted sticker over the cap shrinks to fit one MMS
 *   ([shrinkStickerForEncryptedMms], Kristin 2026-12-24) instead
 *   of chunking; only a sticker that cannot shrink without
 *   losing its animation reports [TooLarge] so the picker
 *   routes it to the chunked Relay-to-Relay path.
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
    val sourceBytes = runCatching { source.readBytes() }.getOrNull()
        ?: return@withContext CustomStickerSendResult.Failed
    val targetDir = File(context.cacheDir, "mms_outgoing").apply { mkdirs() }
    val downscaleCache = File(targetDir, "sticker_downscale")
    // Dynamic budget from the sending carrier's Android carrier
    // config (280 KiB fallback and ceiling; only sizes down).
    val payloadBudgetBytes = if (enforceMmsCap) {
        CarrierMmsLimit.payloadBudgetBytes(context)
    } else {
        com.relay.sms.core.mms.MmsConstants.CARRIER_PAYLOAD_CAP_BYTES
    }
    val staged = customStickerSendFile(
        sourceBytes,
        item.file,
        encrypted,
        targetDir,
        enforceMmsCap,
        downscaleCache,
        payloadBudgetBytes,
    )
    when (val result = staged) {
        is CustomStickerSendFileResult.Ready -> CustomStickerSendResult.Ready(
            uri = fileProviderUri(context, result.file),
            mimeType = result.mimeType,
        )
        CustomStickerSendFileResult.TooLarge -> CustomStickerSendResult.TooLarge
        CustomStickerSendFileResult.Failed -> CustomStickerSendResult.Failed
    }
}

/**
 * Sticker Round B — the sticker send plan applied to sticker
 * [sourceBytes] staged as a file in [targetDir]: plain MMS
 * sends the first frame as PNG (animated WebP, APNG and
 * Telegram `.tgs` included — a still PNG goes as-is), an
 * encrypted thread sends the ORIGINAL bytes untouched (WebP,
 * PNG/APNG or `.tgs` with `application/x-tgsticker`), and a
 * plain sticker over the dynamic MMS budget is automatically
 * downscaled to a transparent PNG under the cap, never
 * JPEG-compressed and never refused. [fileName] is the pack file name (or the
 * `sticker-` send name a linked device uploaded under); the
 * staged file always carries the `sticker-` prefix.
 *
 * The sync send path uses this for a desktop pack-sticker
 * upload: the desktop already renders a plain-MMS WebP / `.tgs`
 * to PNG itself, but it sends a plain APNG as-is and the
 * original on an encrypted thread — applying the plan here, on
 * the phone, makes the send correct whatever the linked
 * device prepared.
 */
suspend fun customStickerSendFile(
    sourceBytes: ByteArray,
    fileName: String,
    encrypted: Boolean,
    targetDir: File,
    /** Notes save stickers into the note, never as MMS: no MMS cap there. */
    enforceMmsCap: Boolean = true,
    /** Cache for derived downscaled PNGs; defaults inside [targetDir]. */
    downscaleCacheDir: File = File(targetDir, "sticker_downscale"),
    /** Dynamic plain-MMS payload budget; fallback when unknown. */
    payloadBudgetBytes: Long =
        com.relay.sms.core.mms.MmsConstants.CARRIER_PAYLOAD_CAP_BYTES,
): CustomStickerSendFileResult = withContext(Dispatchers.IO) {
    if (sourceBytes.isEmpty()) return@withContext CustomStickerSendFileResult.Failed
    // Only WebP/PNG/.tgs ever land in a pack dir (import validation);
    // an unreadable or foreign header fails the send instead of guessing.
    val format = detectStickerFormat(sourceBytes)
        ?: return@withContext CustomStickerSendFileResult.Failed
    val sizeForCap = if (enforceMmsCap) sourceBytes.size.toLong() else 0L
    // Notes keep the original bytes (animation included): no MMS
    // conversion and no cap on that path.
    val keepOriginal = encrypted || !enforceMmsCap
    when (
        decideStickerSend(
            format,
            keepOriginal,
            sizeForCap,
            fileName,
            payloadBudgetBytes,
        )
    ) {
        StickerSendPlan.RefusedTooLarge -> CustomStickerSendFileResult.TooLarge
        is StickerSendPlan.ShrinkEncrypted -> {
            // Encrypted over the cap: shrink to one MMS instead
            // of chunking. Null means the animation cannot be
            // preserved by re-encoding (animated WebP / .tgs) —
            // fall back to the chunked route, never flatten.
            val shrunk = shrinkStickerForEncryptedMms(
                sourceBytes, format, fileName, downscaleCacheDir,
                stickerMmsTargetBytes(payloadBudgetBytes),
            ) ?: return@withContext CustomStickerSendFileResult.TooLarge
            CustomStickerSendFileResult.Ready(file = shrunk.first, mimeType = shrunk.second)
        }
        is StickerSendPlan.DownscaleAsPng -> {
            // Plain MMS over the cap: shrink automatically,
            // transparency kept, first frame for animated.
            val derived = downscaleStickerForMms(
                sourceBytes, format, fileName, downscaleCacheDir,
                stickerMmsTargetBytes(payloadBudgetBytes),
            ) ?: return@withContext CustomStickerSendFileResult.Failed
            CustomStickerSendFileResult.Ready(file = derived, mimeType = "image/png")
        }
        is StickerSendPlan.SendAsPng -> {
            targetDir.mkdirs()
            val target = File(targetDir, stickerSendFileName(fileName, forcePng = true))
            val ok = when {
                format == StickerImageFormat.WEBP || format == StickerImageFormat.JPEG ||
                    format == StickerImageFormat.GIF -> convertWebpBytesToPng(sourceBytes, target)
                format == StickerImageFormat.TGS -> writeBytes(tgsFirstFramePng(sourceBytes), target)
                isApng(sourceBytes) -> writeBytes(apngFirstFramePng(sourceBytes), target)
                else -> writeBytes(sourceBytes, target)
            }
            if (!ok) return@withContext CustomStickerSendFileResult.Failed
            // The first-frame PNG can be larger than the animated
            // original: the MMS cap applies to what actually
            // sends, so an over-cap conversion downscales the
            // same way instead of refusing.
            if (enforceMmsCap && target.length() > payloadBudgetBytes) {
                runCatching { target.delete() }
                val derived = downscaleStickerForMms(
                    sourceBytes, format, fileName, downscaleCacheDir,
                    stickerMmsTargetBytes(payloadBudgetBytes),
                ) ?: return@withContext CustomStickerSendFileResult.Failed
                return@withContext CustomStickerSendFileResult.Ready(
                    file = derived,
                    mimeType = "image/png",
                )
            }
            CustomStickerSendFileResult.Ready(file = target, mimeType = "image/png")
        }
        is StickerSendPlan.SendOriginal -> {
            targetDir.mkdirs()
            val target = File(targetDir, stickerSendFileName(fileName))
            if (!writeBytes(sourceBytes, target)) return@withContext CustomStickerSendFileResult.Failed
            CustomStickerSendFileResult.Ready(file = target, mimeType = format.mimeType)
        }
    }
}

/**
 * WebP bytes → first-frame PNG at [target], through a temp
 * source file (the decoder reads files). The temp file never
 * outlives the conversion.
 */
private fun convertWebpBytesToPng(sourceBytes: ByteArray, target: File): Boolean {
    val temp = File(target.parentFile, target.name + ".src")
    val ok = writeBytes(sourceBytes, temp) && convertWebpToPng(temp, target)
    runCatching { temp.delete() }
    return ok
}

/** Writes [bytes] to [target]; false when there are no bytes or the write fails. */
private fun writeBytes(bytes: ByteArray?, target: File): Boolean {
    if (bytes == null || bytes.isEmpty()) return false
    return runCatching {
        target.outputStream().use { it.write(bytes) }
        true
    }.onFailure { runCatching { target.delete() } }.getOrDefault(false)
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
