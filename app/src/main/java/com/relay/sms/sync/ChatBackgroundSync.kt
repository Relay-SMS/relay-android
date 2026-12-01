/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import java.util.Base64
import kotlin.math.roundToInt

/**
 * Round 72 — the `set_chat_background` frame's pure shape: the
 * wire values, the validation, and the brightness conversion.
 * No Android, no I/O, no Room — plain JVM, so the frame
 * encode/decode, the hub relay, the receive-and-apply path and
 * the snapshot all test without a device.
 *
 * The frame (SYNC_PROTOCOL.md, "Chat background sync") is the
 * same in both directions: a linked device sends it to the hub
 * to set a background, the hub applies it and forwards it to
 * every other linked device, and the hub sends one per
 * conversation with a non-default background after every
 * snapshot. `image_b64` is STANDARD base64 (not base64url — the
 * spec spells it "base64 JPEG"); the decoder accepts base64url
 * too, so a sender that used the chunk alphabet still lands.
 *
 * No chunked transfer: a stored background is a JPEG downscaled
 * to 1080 px at quality 85 (see
 * [com.relay.sms.ui.appearance.ChatBackgroundStore]), so even
 * a busy photo is a few hundred KB — well inside one WebSocket
 * text frame, the same single-frame precedent as
 * `set_contact_photo` (512 KB). A decoded image over
 * [MAX_CHAT_BACKGROUND_IMAGE_BYTES] is refused instead of
 * chunked: it cannot be a picker-produced background.
 *
 * Backgrounds only — never gradients: a gradient id is not a
 * background kind, and this file has no gradient branch.
 */
object ChatBackgroundKind {
    /** An image background — `image_b64` carries the JPEG, `brightness` the dimming. */
    const val IMAGE = "image"

    /** A solid-colour background — `color` carries the `"#RRGGBB"`. */
    const val COLOR = "color"

    /** No background — the default theme background; removes the stored image too. */
    const val CLEAR = "clear"
}

/**
 * The largest decoded background image the wire accepts, in
 * bytes. A 1080 px JPEG at quality 85 is a few hundred KB even
 * for a noisy photo; 2 MiB is headroom, not a target — anything
 * over it is refused as `invalid_request`, never chunked.
 */
const val MAX_CHAT_BACKGROUND_IMAGE_BYTES = 2 * 1024 * 1024

/**
 * One validated `set_chat_background` frame, ready to apply:
 * the image bytes (already a JPEG, already downscaled by the
 * sender), the solid colour as an ARGB Int, or the clear. `null`
 * from [SyncProtocol.SetChatBackground.toBackgroundUpdate]
 * means the frame is unusable — a bad kind, a bad colour, bad
 * base64, an oversized or non-JPEG image, or a brightness
 * outside 0–100 — and the caller answers `invalid_request`.
 */
sealed interface ChatBackgroundUpdate {
    /** An image background: the JPEG bytes and the dimming (null = the per-theme default). */
    data class Image(val bytes: ByteArray, val brightness: Float?) : ChatBackgroundUpdate

    /** A solid-colour background: the fully-opaque ARGB Int. */
    data class Color(val argb: Int) : ChatBackgroundUpdate

    /** Clear back to the default theme background. */
    data object Clear : ChatBackgroundUpdate
}

/**
 * Validates this frame into an applyable update, or `null`
 * when it is unusable. The brightness rides only on an image
 * (a colour ignores it, a clear drops it); an image with no
 * brightness keeps the default until the user drags the slider.
 */
fun SyncProtocol.SetChatBackground.toBackgroundUpdate(): ChatBackgroundUpdate? = when (kind) {
    ChatBackgroundKind.IMAGE -> {
        val bytes = imageB64?.let { decodeBackgroundBytes(it) } ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_CHAT_BACKGROUND_IMAGE_BYTES) return null
        if (!isJpeg(bytes)) return null
        val brightness = brightness?.let { if (it in 0..100) it / 100f else return null }
        ChatBackgroundUpdate.Image(bytes, brightness)
    }
    ChatBackgroundKind.COLOR -> {
        val argb = color.parseChatColorArgb() ?: return null
        ChatBackgroundUpdate.Color(argb)
    }
    ChatBackgroundKind.CLEAR -> ChatBackgroundUpdate.Clear
    else -> null
}

/**
 * Builds the frame for a conversation's current background:
 * an image when bytes are present, a solid colour when an
 * ARGB colour is present, a clear otherwise. The brightness
 * (0.0–1.0 locally) rides only on an image, as the wire's
 * 0–100 Int.
 */
fun buildSetChatBackground(
    conversationId: Long,
    imageBytes: ByteArray?,
    colorArgb: Int?,
    brightness: Float?,
): SyncProtocol.SetChatBackground = when {
    imageBytes != null -> SyncProtocol.SetChatBackground(
        conversationId = conversationId.toString(),
        kind = ChatBackgroundKind.IMAGE,
        imageB64 = Base64.getEncoder().encodeToString(imageBytes),
        brightness = brightnessToWire(brightness),
    )
    colorArgb != null -> SyncProtocol.SetChatBackground(
        conversationId = conversationId.toString(),
        kind = ChatBackgroundKind.COLOR,
        color = colorArgb.toChatColorHex(),
    )
    else -> SyncProtocol.SetChatBackground(
        conversationId = conversationId.toString(),
        kind = ChatBackgroundKind.CLEAR,
    )
}

/** The local 0.0–1.0 brightness as the wire's 0–100 Int (null = the default). */
fun brightnessToWire(brightness: Float?): Int? =
    brightness?.let { (it * 100f).roundToInt().coerceIn(0, 100) }

/** Decodes standard base64, falling back to base64url; `null` when neither decodes. */
internal fun decodeBackgroundBytes(encoded: String): ByteArray? {
    runCatching { return Base64.getDecoder().decode(encoded) }
    return runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull()
}

/** True when [bytes] start with the JPEG SOI marker — every JPEG does, nothing else we store does. */
internal fun isJpeg(bytes: ByteArray): Boolean =
    bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
