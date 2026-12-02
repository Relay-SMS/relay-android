/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.net.Uri

/**
 * Round A — the outcome of resolving one custom-pack sticker to
 * a sendable URI (see [customStickerSendUri]).
 */
sealed interface CustomStickerSendResult {
    data class Ready(val uri: Uri, val mimeType: String) : CustomStickerSendResult
    data object TooLarge : CustomStickerSendResult
    data object Failed : CustomStickerSendResult
}
