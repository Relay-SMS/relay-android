/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import android.net.Uri
import androidx.compose.ui.graphics.Color
import com.relay.sms.domain.model.Conversation

/**
 * Round 71 (item 15) — the per-conversation custom background, as
 * the thread screen renders it. Exactly one of [imagePath] /
 * [colorArgb] is set at a time (the write layer upholds this); all
 * null = the default theme background. [brightness] is the
 * wallpaper brightness, 0.0 (fully dimmed) to 1.0 (no dimming);
 * `null` = the per-theme default until the user drags the slider.
 * It is only meaningful with an image — a solid colour ignores it
 * and never shows the slider.
 *
 * The background syncs (round 72): a pick on one device
 * becomes a `set_chat_background` frame (SYNC_PROTOCOL.md,
 * "Chat background sync") — the hub applies it and forwards
 * it to every linked device, and the hub sends the current
 * backgrounds after every snapshot — so the same background
 * shows on every device. Nothing here ever reaches the wire
 * directly: the sync layer builds the frame from these fields.
 */
data class ConversationBackground(
    val imagePath: String? = null,
    val colorArgb: Int? = null,
    val brightness: Float? = null,
) {
    /** No custom background — the thread keeps its theme background. */
    val isDefault: Boolean get() = imagePath == null && colorArgb == null

    /** An image background is set (a solid colour or none → false). */
    val hasImage: Boolean get() = imagePath != null

    /**
     * The brightness slider belongs in the picker only for an image
     * background: a solid colour is already flat, and with no
     * background there is nothing to dim.
     */
    val showsBrightnessSlider: Boolean get() = imagePath != null

    /**
     * The dimming overlay's opacity over the image, `null` when
     * there is no image (a solid colour needs no overlay). The
     * overlay sits OVER the image but UNDER the bubbles, so the
     * opaque bubbles — and the text inside them — are unaffected;
     * it exists for the date separators and system text that sit
     * directly on the background, and to tame a busy photo.
     *
     * The standard (WhatsApp / Telegram / Signal): dark mode dims
     * more, light mode less. The stored [brightness] (or the
     * [DEFAULT_BRIGHTNESS] when the user never touched the slider)
     * drives it: 1.0 = full brightness (no dimming), 0.0 = fully
     * dimmed (the image nearly black / washed out). Dark mode maps
     * brightness to a black overlay at opacity `1 - brightness`
     * (default 0.50); light mode to a white overlay at 0.6× that
     * strength (default 0.30 — the desktop picker's light default
     * too, so the same background looks the same on both) — a white
     * overlay lightens the image, which keeps the dark separator
     * text readable on it, where a black overlay in light mode
     * would darken it towards the text.
     */
    fun overlayAlpha(isDark: Boolean): Float? {
        if (imagePath == null) return null
        val clamped = (brightness ?: DEFAULT_BRIGHTNESS).coerceIn(0f, 1f)
        val undimmed = 1f - clamped
        return if (isDark) undimmed else undimmed * LIGHT_OVERLAY_SCALE
    }

    /** The overlay's colour (black in dark mode, white in light), `null` without an image. */
    fun overlayColor(isDark: Boolean): Color? {
        if (imagePath == null) return null
        return if (isDark) Color.Black else Color.White
    }

    /**
     * The cut-out ring colour for the group sender avatars
     * ([GroupSenderAvatarCircle]): the ring is drawn in the canvas
     * colour so the avatar reads as cut out where it overlaps a
     * bubble. Over a custom background that canvas colour is wrong:
     * a solid colour keeps its cut-out with the ring in the solid
     * colour itself (invisible where the circle sits on the
     * background), while an image has no single canvas colour — the
     * ring is [Color.Transparent] (no visible ring) rather than a
     * flat theme-colour halo over the photo. Default background →
     * the theme background, as before. Round 72 — the "ring" is a
     * solid backing circle BEHIND the avatar, not a border stroke;
     * [Color.Transparent] now means NO backing circle at all.
     */
    fun avatarRingColor(themeBackground: Color): Color = when {
        imagePath != null -> Color.Transparent
        colorArgb != null -> Color(colorArgb)
        else -> themeBackground
    }

    companion object {
        /** Slider position (and dimming) until the user drags it: half brightness. */
        const val DEFAULT_BRIGHTNESS = 0.5f

        /** Light mode dims at a little over half the dark mode's strength for the same brightness. */
        const val LIGHT_OVERLAY_SCALE = 0.6f

        fun from(conversation: Conversation?): ConversationBackground? {
            if (conversation == null) return null
            val background = ConversationBackground(
                imagePath = conversation.backgroundImagePath,
                colorArgb = conversation.backgroundColorArgb,
                brightness = conversation.backgroundBrightness,
            )
            return if (background.isDefault) null else background
        }
    }
}

/**
 * Round 71 (item 15) — what the user chose in the Background
 * section of the picker, as the dialog reports it on Save. The
 * dialog only reports when the user actually touched the section,
 * so a bubble-colour-only Save never resets a background. A new
 * image resets the brightness to the per-theme default (`null`)
 * unless the user dragged the slider; keeping the image carries
 * the (possibly new) brightness with it.
 */
sealed interface BackgroundChoice {
    /** Clear back to the default theme background (deletes the stored image file too). */
    data object None : BackgroundChoice

    /** A solid colour from the preset palette (clears any image). */
    data class SolidColor(val argb: Int) : BackgroundChoice

    /** A freshly picked image, with the slider value (`null` = default). */
    data class NewImage(val uri: Uri, val brightness: Float?) : BackgroundChoice

    /** The existing image, kept, with the slider value (`null` = default). */
    data class KeepImage(val brightness: Float?) : BackgroundChoice
}
