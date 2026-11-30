/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import com.relay.sms.R

/**
 * Round 71 item 14 — subtle viewport-anchored gradients for the
 * outgoing bubbles, from Kristin's Signal-picker screenshot: Signal's
 * gradient is NOT per-bubble, it spans the visible thread — the
 * bubbles at the top are darker and the ones at the bottom lighter,
 * as the gradient goes down the screen. Relay's version does the
 * same: each visible OUTGOING bubble's colour is an interpolation
 * between the gradient's top and bottom colours, by that bubble's
 * vertical position among the visible outgoing bubbles (topmost
 * visible = top colour, bottommost visible = bottom colour). As the
 * user scrolls the gradient re-applies to the newly visible bubbles.
 * Incoming bubbles keep their solid colour, as today.
 *
 * Subtle, not drastic: each gradient's two colours are CLOSE (same
 * family, a small lightness step). Both ends pass the palette's
 * WCAG AA contract (≥ 4.5:1 vs white text) — verified by real
 * contrast calculation, like the solids:
 * - olive #6F6A59 5.41:1 → #7A7460 4.67:1
 * - blue #1E4FD8 6.63:1 → #4668E8 4.77:1
 * - violet #5F3DF0 6.15:1 → #6D4AFF 5.15:1
 * - teal #00695C 6.61:1 → #0A7D6C 5.04:1
 * Each gradient is anchored to a palette solid where one exists
 * (olive, brand blue, mauve, teal), so the gradient reads as a
 * shading of a colour the user already knows.
 *
 * Storage + sync: a gradient is a named preset — the conversation
 * stores only its stable [BubbleGradientPreset.id] in
 * `ConversationEntity.bubbleGradientId` (nullable TEXT column,
 * schema v34; `null` = no gradient), and the id rides the wire as
 * `chat_gradient` on CONVERSATION and `gradient` on the
 * `set_chat_color` frame, exactly like the solid colour rides
 * `chat_color` (see SYNC_PROTOCOL.md, "Chat color sync"). The two
 * colours live in code on both sides, so the wire stays a short
 * stable id — an unknown id parses to "no gradient", never a
 * dropped conversation. A gradient and a solid colour are mutually
 * exclusive on a row: picking one clears the other.
 *
 * Rendering: the gradient resolution is pure ([colorAt],
 * [colorsForVisibleOutgoing]) so it is unit-testable on plain JVM.
 * The thread screen computes the visible outgoing ids in screen
 * order (top to bottom) from the LazyColumn layout info and hands
 * each bubble its interpolated ARGB through the existing
 * `customBubbleColorArgb` parameter — [MessageBubble] and friends
 * need no new parameter (they sit at the Detekt 20-parameter
 * limit) and `resolveBubbleColors` needs no change: the
 * interpolated colour IS the custom colour for that bubble.
 */
internal object BubbleGradient {

    /** One gradient preset: its stable wire id and its two ends (top = darker, bottom = lighter). */
    data class Preset(val id: String, val top: Color, val bottom: Color, val nameRes: Int)

    /** Olive gradient — #6F6A59 as the top end, as Kristin asked. */
    val OLIVE: Preset = Preset(
        id = "olive",
        top = Color(0xFF6F6A59),
        bottom = Color(0xFF7A7460),
        nameRes = R.string.appearance_gradient_olive,
    )

    /** Blue gradient — brand blue shading down to a lighter blue. */
    val BLUE: Preset = Preset(
        id = "blue",
        top = Color(0xFF1E4FD8),
        bottom = Color(0xFF4668E8),
        nameRes = R.string.appearance_gradient_blue,
    )

    /** Violet gradient — a deeper violet shading down to the mauve solid. */
    val VIOLET: Preset = Preset(
        id = "violet",
        top = Color(0xFF5F3DF0),
        bottom = Color(0xFF6D4AFF),
        nameRes = R.string.appearance_gradient_violet,
    )

    /** Teal gradient — the teal solid shading down to a lighter teal. */
    val TEAL: Preset = Preset(
        id = "teal",
        top = Color(0xFF00695C),
        bottom = Color(0xFF0A7D6C),
        nameRes = R.string.appearance_gradient_teal,
    )

    /** All presets, in picker order. */
    val GRADIENTS: List<Preset> = listOf(OLIVE, BLUE, VIOLET, TEAL)

    /** The preset for a stored/wire id, or null when there is none (or the id is unknown). */
    fun byId(id: String?): Preset? = GRADIENTS.firstOrNull { it.id == id }

    /** Whether [id] names a preset this build knows — the wire validation for `chat_gradient`. */
    fun isKnownId(id: String?): Boolean = byId(id) != null

    /**
     * The gradient colour at [fraction] (0 = top colour, 1 = bottom
     * colour), clamped to the ends. Linear interpolation in sRGB,
     * the same space the palette colours are defined in.
     */
    fun colorAt(preset: Preset, fraction: Float): Color =
        lerp(preset.top, preset.bottom, fraction.coerceIn(0f, 1f))

    /**
     * The interpolated ARGB for each visible outgoing bubble, keyed
     * by message id. [visibleOutgoingIdsTopToBottom] is the visible
     * outgoing message ids in SCREEN order (topmost first) — the
     * caller derives it from the LazyColumn layout info. The
     * topmost visible bubble gets the top colour (fraction 0), the
     * bottommost the bottom colour (fraction 1), the ones between
     * evenly spaced. A single visible bubble is the topmost, so it
     * gets the top colour. No gradient or no visible outgoing
     * bubble → an empty map (the caller falls back to the solid
     * colour or the default).
     */
    fun colorsForVisibleOutgoing(
        preset: Preset?,
        visibleOutgoingIdsTopToBottom: List<Long>,
    ): Map<Long, Int> {
        if (preset == null || visibleOutgoingIdsTopToBottom.isEmpty()) return emptyMap()
        val count = visibleOutgoingIdsTopToBottom.size
        return visibleOutgoingIdsTopToBottom.mapIndexed { index, id ->
            val fraction = if (count == 1) 0f else index.toFloat() / (count - 1)
            id to colorAt(preset, fraction).toArgb()
        }.toMap()
    }
}
