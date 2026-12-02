/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.core.mms.MmsConstants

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
 * - The MMS cap is 280 KB total ([MmsConstants.CARRIER_PAYLOAD_CAP_BYTES]):
 *   a sticker over the cap is REFUSED with a clear message. It is
 *   NOT JPEG-compressed like photos — that would destroy the
 *   transparency the import check just verified. (The existing image
 *   path compresses photos to JPEG; stickers are exempt from that
 *   step in `ThreadViewModel.onAttachmentPicked` for exactly this
 *   reason.)
 * - No pack offer rides on a single send in v1.
 */
sealed interface StickerSendPlan {
    /** Send as PNG (already PNG, or WebP converted at send time). */
    data class SendAsPng(val fileName: String) : StickerSendPlan

    /** Send the original file untouched (E2E path only). */
    data class SendOriginal(val fileName: String, val mimeType: String) : StickerSendPlan

    /** Refuse: the sticker alone exceeds the MMS cap. */
    data object RefusedTooLarge : StickerSendPlan
}

fun decideStickerSend(
    format: StickerImageFormat,
    encrypted: Boolean,
    sizeBytes: Long,
    fileName: String,
): StickerSendPlan {
    if (sizeBytes > MmsConstants.CARRIER_PAYLOAD_CAP_BYTES) return StickerSendPlan.RefusedTooLarge
    return if (encrypted) {
        StickerSendPlan.SendOriginal(stickerSendFileName(fileName), format.mimeType)
    } else {
        // Plain: a WebP is converted to PNG at send time, so the
        // staged name is always `.png` (see `customStickerSendUri`).
        StickerSendPlan.SendAsPng(stickerSendFileName(fileName, forcePng = true))
    }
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
        else -> null
    }
