/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.net.Uri
import java.io.File

/**
 * Round A — the outcome of resolving one custom-pack sticker to
 * a sendable URI (see [customStickerSendUri]).
 */
sealed interface CustomStickerSendResult {
    data class Ready(val uri: Uri, val mimeType: String) : CustomStickerSendResult
    data object TooLarge : CustomStickerSendResult
    data object Failed : CustomStickerSendResult
}

/**
 * Sticker Round B — the outcome of applying the sticker send
 * plan to sticker bytes staged as a file (see
 * [customStickerSendFile]): the sync send path takes files,
 * not URIs. [Ready.file] carries the `sticker-` send name;
 * [Ready.mimeType] is `image/png` for a plain-MMS first frame,
 * the original format's type (`image/webp`, `image/png`,
 * `application/x-tgsticker`) on an encrypted thread.
 */
sealed interface CustomStickerSendFileResult {
    data class Ready(val file: File, val mimeType: String) : CustomStickerSendFileResult
    data object TooLarge : CustomStickerSendFileResult
    data object Failed : CustomStickerSendFileResult
}
