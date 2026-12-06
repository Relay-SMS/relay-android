/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.domain.model.Attachment

/** True for a GIF attachment, by MIME type or file name. */
internal fun Attachment.isGifAttachment(): Boolean =
    mimeType.equals("image/gif", ignoreCase = true) ||
        fileName?.endsWith(".gif", ignoreCase = true) == true

/**
 * Tile height for a GIF at tile width: its real aspect, capped
 * to the photo tile's height so a portrait GIF cannot swallow
 * the thread. Unknown dimensions (incoming MMS rows often carry
 * none) start at a 4:3 tile; the image preview re-sizes from the
 * decoded intrinsic size once Coil reports it.
 */
internal fun gifTileHeight(
    widthPx: Int?,
    heightPx: Int?,
): Dp {
    if (widthPx == null || heightPx == null) {
        return 180.dp
    }
    if (widthPx <= 0 || heightPx <= 0) {
        return 180.dp
    }
    val aspectHeight = MEDIA_IMAGE_WIDTH * (heightPx.toFloat() / widthPx.toFloat())
    return aspectHeight.coerceIn(80.dp, MEDIA_IMAGE_HEIGHT)
}

/**
 * A GIF always fits its whole frame — never cover-cropped into
 * the portrait photo tile, which cut the sides (and any text
 * on them) off a landscape GIF (Kristin 2026-12-05). Photos
 * keep the uniform cover tile.
 */
internal fun imagePreviewContentScale(isGif: Boolean): ContentScale =
    if (isGif) ContentScale.Fit else ContentScale.Crop
