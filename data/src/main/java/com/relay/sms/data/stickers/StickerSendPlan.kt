/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.core.mms.MmsConstants
import com.relay.sms.core.mms.MmsSizePolicy
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Round A — the single-sticker send decision, pure Kotlin so it is
 * unit-tested without a device.
 *
 * - Plain MMS: carriers expect `image/png` and non-Relay apps may not
 *   render WebP in MMS — a WebP sticker is converted to PNG at send
 *   time (see `customStickerSendUri`, app module). A still PNG goes
 *   as-is. Animated stickers (animated WebP, APNG, Telegram .tgs)
 *   send their FIRST FRAME as PNG on plain MMS — the animation only
 *   travels Relay-to-Relay.
 * - E2E (Relay-to-Relay, encrypted 1:1 or group): the original WebP
 *   goes through the existing E2E media path (per-file AES-256-GCM,
 *   format-agnostic — see `E2eMediaGate`), so no conversion and no
 *   quality loss.
 * - Either way the staged file keeps the `sticker-` prefix: desktop
 *   sticker detection, the Photos tab and the file-rename fix all
 *   match on it.
 * - The MMS cap is the dynamic payload budget from the sending
 *   carrier's Android carrier config ([MmsSizePolicy], 280 KiB
 *   fallback and ceiling; detection only sizes down).
 *   A plain-MMS sticker over the cap is automatically downscaled as a
 *   transparent PNG (never JPEG-flattened, never a can't-send prompt).
 *   An encrypted sticker over the cap is shrunk to fit one MMS
 *   instead of chunking across two (Kristin 2026-12-24: a sticker
 *   just under the 300 KB import cap loses only a few percent to
 *   fit the 280 KiB ceiling; revert if quality visibly suffers).
 *   Only when shrinking cannot preserve the sticker (animated
 *   WebP / .tgs frames cannot be re-encoded with platform APIs)
 *   does the send fall back to the [RefusedTooLarge] signal so
 *   the picker routes it to the chunked Relay-to-Relay path.
 * - No pack offer rides on a single send in v1.
 */
sealed interface StickerSendPlan {
    /** Send as PNG (already PNG, or WebP converted at send time). */
    data class SendAsPng(val fileName: String) : StickerSendPlan

    /** Plain MMS only: downscale/re-encode as transparent PNG under the cap. */
    data class DownscaleAsPng(val fileName: String) : StickerSendPlan

    /** Send the original file untouched (E2E path only). */
    data class SendOriginal(val fileName: String, val mimeType: String) : StickerSendPlan

    /**
     * Encrypted only: over the single-MMS cap, so shrink it to fit
     * one MMS (animation and transparency preserved where the
     * format allows re-encoding) instead of chunking. A shrink
     * that cannot preserve the sticker falls back to
     * [RefusedTooLarge] at staging time.
     */
    data class ShrinkEncrypted(val fileName: String) : StickerSendPlan

    /** Encrypted only: cannot shrink, so chunk it Relay-to-Relay. */
    data object RefusedTooLarge : StickerSendPlan
}

/**
 * Derived plain-MMS stickers target 256 KiB at the fallback
 * budget, safely under the payload cap, leaving room for overhead
 * and a short caption if one ever rides along.
 */
const val STICKER_MMS_TARGET_BYTES: Long = 256L * 1024L

/** Derived-sticker target inside a dynamic [payloadBudgetBytes]. */
fun stickerMmsTargetBytes(payloadBudgetBytes: Long): Long =
    MmsSizePolicy.stickerTargetBytes(payloadBudgetBytes)

/** Longest-side ladder for the transparent-PNG downscale, largest first. */
val STICKER_MMS_DOWNSCALE_SIDES: IntArray =
    intArrayOf(512, 448, 384, 320, 256, 192, 128, 96, 64)

fun decideStickerSend(
    format: StickerImageFormat,
    encrypted: Boolean,
    sizeBytes: Long,
    fileName: String,
    payloadBudgetBytes: Long = MmsConstants.CARRIER_PAYLOAD_CAP_BYTES,
): StickerSendPlan {
    if (sizeBytes > payloadBudgetBytes) {
        return if (encrypted) {
            StickerSendPlan.ShrinkEncrypted(stickerSendFileName(fileName))
        } else {
            StickerSendPlan.DownscaleAsPng(stickerSendFileName(fileName, forcePng = true))
        }
    }
    return if (encrypted) {
        StickerSendPlan.SendOriginal(stickerSendFileName(fileName), format.mimeType)
    } else {
        // Plain: a WebP is converted to PNG at send time, so the
        // staged name is always `.png` (see `customStickerSendUri`).
        StickerSendPlan.SendAsPng(stickerSendFileName(fileName, forcePng = true))
    }
}

/**
 * The longest sides to try, in order, for a sticker whose first
 * frame is [sourceWidth]×[sourceHeight] and whose encoded size is
 * about [sourceBytes]. Starts at the ladder step the byte ratio
 * predicts will fit (PNG bytes scale roughly with pixel area), so
 * the common case encodes once instead of walking every step, then
 * keeps stepping down to 64px — a 64px transparent PNG is far
 * under the target, so a decodable sticker always lands.
 */
fun stickerMmsDownscaleSides(
    sourceWidth: Int,
    sourceHeight: Int,
    sourceBytes: Long,
    targetBytes: Long = STICKER_MMS_TARGET_BYTES,
): List<Int> {
    val longest = max(sourceWidth, sourceHeight)
    if (longest <= 0) return emptyList()
    val capped = min(longest, STICKER_MMS_DOWNSCALE_SIDES.first())
    val ratio = if (sourceBytes > targetBytes && targetBytes > 0) {
        sqrt(targetBytes.toDouble() / sourceBytes.toDouble())
    } else {
        1.0
    }
    val predicted = max(64, (capped * ratio).roundToInt())
    val start = STICKER_MMS_DOWNSCALE_SIDES.firstOrNull { it <= predicted }
        ?: STICKER_MMS_DOWNSCALE_SIDES.last()
    return STICKER_MMS_DOWNSCALE_SIDES.filter { it <= start && it <= capped }
        .ifEmpty { listOf(min(capped, STICKER_MMS_DOWNSCALE_SIDES.last())) }
}

/** Dimensions for [longestSide], aspect preserved, never below 1px. */
fun stickerScaledDimensions(
    sourceWidth: Int,
    sourceHeight: Int,
    longestSide: Int,
): Pair<Int, Int>? {
    val longest = max(sourceWidth, sourceHeight)
    if (sourceWidth <= 0 || sourceHeight <= 0 || longestSide <= 0) return null
    if (longest <= longestSide) return sourceWidth to sourceHeight
    val scale = longestSide.toFloat() / longest.toFloat()
    return max(1, (sourceWidth * scale).roundToInt()) to
        max(1, (sourceHeight * scale).roundToInt())
}

/**
 * The send-time file name: always `sticker-<stem>.<ext>`, with the
 * plain conversion forcing `.png`. An input that already carries the
 * prefix is never doubled.
 */
fun stickerSendFileName(fileName: String, forcePng: Boolean = false): String {
    val base = fileName.substringAfterLast('/').substringAfterLast('\\')
    val stem = base.substringBeforeLast('.', base).removePrefix(MmsConstants.STICKER_FILENAME_PREFIX)
    val ext = if (forcePng) "png" else base.substringAfterLast('.', "").ifEmpty { "png" }
    return "${MmsConstants.STICKER_FILENAME_PREFIX}$stem.$ext"
}

/**
 * The MIME type a sticker file name implies, or null for other
 * names. Staging needs this for `.tgs`: the content resolver has no
 * type for it, and the photo fallback would mislabel the sticker
 * `image/jpeg` on the wire and in the stored row.
 */
fun stickerMimeTypeForFileName(fileName: String?): String? =
    when (fileName?.substringAfterLast('.', "")?.lowercase()) {
        "tgs" -> StickerImageFormat.TGS.mimeType
        "webp" -> StickerImageFormat.WEBP.mimeType
        "png" -> StickerImageFormat.PNG.mimeType
        "jpg", "jpeg" -> StickerImageFormat.JPEG.mimeType
        "gif" -> StickerImageFormat.GIF.mimeType
        else -> null
    }
