/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.relay.sms.domain.model.Attachment
import com.relay.sms.ui.components.isEmojiOnlyMessage

/**
 * Round 32 — the Photos tab is real photos only: no GIFs, no
 * stickers (the desktop detail pane's rule). GIFs are exact
 * (`image/gif`); stickers have no marker in the metadata, so they
 * are caught by the same heuristic as the desktop — the
 * `sticker-` filename the app gives its own sticker renders, or a
 * 512×512 (or 72×72 fallback) PNG or WebP sent with no caption
 * (stickers are rendered at 512px and sent bare). A real 512×512
 * square PNG with no caption is also hidden — rare, and accepted.
 *
 * Round 33 — the dimensions arm could never fire for a RECEIVED
 * sticker: incoming MMS rows store `width`/`height` as `null`
 * (see `ConversationMirror.inscrireMmsRecu` and the system import)
 * and their filenames are generated (`in-<ts>-<uuid>.png`), so
 * neither arm matched and the sticker stayed in Images. The
 * dimensions now arrive two ways: probed at import for new MMS,
 * and probed from the bytes at read time for existing rows (see
 * `MediaGalleryViewModel`), so the metadata the filter sees is
 * complete by the time it runs. The filename arm also widens
 * from a `sticker-` prefix to any name CONTAINING "sticker"
 * (other apps name their sticker files differently).
 *
 * Round 33 follow-up — the dimensions arm gains a second size:
 * 72×72. That is the bundled Twemoji PNG `stickerSendUri` falls
 * back to when the SVG render fails, so a sticker sent from the
 * phone can be 72×72 instead of 512×512. Same body rule as the
 * 512 arm (blank or emoji-only caption); no real photo is 72×72.
 *
 * Round 36 — the dimensions arm also covers WebP: people
 * switching to Relay bring WebP stickers from their old app,
 * and a 512×512 (or 72×72) WebP sent bare is a sticker the
 * same way a PNG is. Same body rule, same sizes; a real
 * 512×512 WebP photo with no caption is hidden too — rare,
 * and accepted, like the PNG case.
 *
 * Round 36 — the dimensions can also arrive from the system
 * MMS store: when the cache file is gone, the gallery
 * re-probes the bytes there (see `MediaGalleryViewModel`), so
 * an old sticker whose file was pruned is still caught.
 *
 * Kristin 2026-12-28 — the size arm is no longer square-only:
 * sticker import normalizes the LONGEST side to 512, so a
 * non-square sticker (the transparent cat, 512×384-shaped)
 * slipped past both square sizes. Any PNG/WebP with both
 * sides at most 512 sent bare is sticker-shaped, matching
 * the thread's grouping/rendering rule; a real small
 * PNG/WebP photo sent bare is hidden too — the same accepted
 * tradeoff as the square arm, widened to the sticker canvas.
 * Later that day Maria's opaque bunny greeting cards proved
 * that tradeoff wrong in a plain group thread, so the size
 * arm now stands down when the gallery probe verdicts the
 * image fully opaque (`hasTransparency == false`): stickers
 * are transparent, greeting cards are not.
 *
 * When the metadata has no dimensions (`null`) — a file that could
 * not be probed — only the filename arm applies.
 */
internal fun Attachment.isPhotosTabItem(): Boolean {
    return isImage &&
        !mimeType.equals("image/gif", ignoreCase = true) &&
        !isStickerAttachment()
}

/**
 * Round 62 — the undecryptable-ciphertext filename, the mobile port
 * of the desktop round-60 (d) hide (`detailMedia.ts`):
 * `relay-media-<16 lowercase hex>.bin` is the encrypted-MMS
 * ciphertext part, exposed under its raw name only when the media
 * key never arrived or was pruned (the phone's `E2eMediaKeyMessage`
 * — the id is the 16-hex file id). With a key the phone maps the
 * original name/mime/size instead, so this name means
 * "undecryptable here": the row hides from the Files tab (a dead
 * row that only reads as a glitch), the message stays in the thread
 * with its failed placeholder, and the row reappears under its real
 * name if the key later arrives (the phone re-sends the message
 * with the original metadata). Exact match only — a real file that
 * merely starts with the prefix is not hidden. The Photos/Videos
 * tabs need no arm: a `.bin` is `application/octet-stream`, never
 * image/video, so it only ever lands in Files.
 */
internal fun Attachment.isUndecryptableMedia(): Boolean {
    val name = fileName ?: return false
    return UNDECRYPTABLE_MEDIA_NAME_REGEX.matches(name)
}

private val UNDECRYPTABLE_MEDIA_NAME_REGEX =
    Regex("^relay-media-[0-9a-f]{16}\\.bin$")

internal fun Attachment.isStickerAttachment(): Boolean {
    val fileNameMatch = (fileName ?: "").contains("sticker", ignoreCase = true)
    // No message body to judge the caption arm — only hide on
    // evidence, never on its absence.
    val body = messageBody
    // A probed-opaque small image is a photo, not a sticker
    // (Maria's bunny greeting cards, Kristin 2026-12-28): the
    // size arm stands down on that verdict, like the thread's.
    val dimensionsMatch = body != null &&
        isStickerImageType() &&
        hasTransparency != false &&
        isStickerSize(width, height) &&
        (body.isBlank() || body.isEmojiOnlyMessage())
    return fileNameMatch || dimensionsMatch
}

/** The dimensions arm covers PNG and WebP stickers (round 36). */
private fun Attachment.isStickerImageType(): Boolean =
    mimeType.equals("image/png", ignoreCase = true) ||
        mimeType.equals("image/webp", ignoreCase = true)

/**
 * Sticker-shaped: both sides within the 512px sticker canvas
 * (512 is the SVG render's longest side; the 72px bundled-PNG
 * fallback sits inside it too).
 */
private fun isStickerSize(width: Int?, height: Int?): Boolean =
    width != null && height != null &&
        width in 1..STICKER_SIZE_PX && height in 1..STICKER_SIZE_PX

private const val STICKER_SIZE_PX = 512
