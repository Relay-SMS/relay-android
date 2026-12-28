/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.ui.theme.RelayMotion
import kotlin.math.PI
import kotlin.math.sin

/**
 * Kristin 2026-12-26 — reaction landing animation, tried after seeing how
 * much motion Google Messages gives reactions: the emoji badge pops in on
 * an arc toward the bubble corner, the bubble gives a small pulse as it
 * lands, and a few emojis get their own flavour — a heart bursts tiny
 * hearts, a thumbs-up tilts as it settles, a laugh shakes. Everything
 * else just pops. Material standard springs throughout (damping 0.9,
 * minimal overshoot — the pop comes from the spring settling past 1, not
 * expressive bounce).
 *
 * Kristin 2026-12-27 device video: the first version read as a quick
 * jump/jerk — the default spring finished before the arc registered and
 * the burst/pulse cut out as progress crossed 1 into overshoot. The arc
 * is now larger, the spring is the slow standard token so the travel is
 * actually seen, the badge scale has an explicit pop peak before it
 * settles, and burst/pulse stay alive through the overshoot.
 *
 * The animation runs only when the reaction CHANGES while the bubble is
 * on screen — a reaction that is already there when the thread opens or
 * scrolls into view never animates (the sticker fly-up lesson: initial
 * placement is instant). Removing a reaction does not animate.
 */
enum class ReactionLandKind { Heart, Thumbs, Laugh, Plain }

/** Which landing flavour [emoji] gets. Multi-emoji badges take the first match. */
fun reactionLandKind(emoji: String): ReactionLandKind = when {
    HEART_MARKERS.any { emoji.contains(it) } -> ReactionLandKind.Heart
    LAUGH_MARKERS.any { emoji.contains(it) } -> ReactionLandKind.Laugh
    THUMBS_MARKERS.any { emoji.contains(it) } -> ReactionLandKind.Thumbs
    else -> ReactionLandKind.Plain
}

private val HEART_MARKERS = listOf(
    "❤", "♥", "💙", "💚", "💛", "🧡", "💜", "🖤",
    "🤍", "🤎", "💖", "💗", "💓", "💕",
)
private val LAUGH_MARKERS = listOf("😂", "🤣", "😆", "😄", "😹")
private val THUMBS_MARKERS = listOf("👍", "👎")

/** Live state of one bubble's landing animation. */
class ReactionLandState(
    /** 0 = not started, 1 = landed; the standard spring may overshoot past 1. */
    val progress: Float,
    val kind: ReactionLandKind,
) {
    val active: Boolean get() = progress > 0f && progress != 1f
}

/**
 * Tracks [emoji] across recompositions and runs the landing spring when it
 * changes to a new non-null value after first composition. Must be called
 * unconditionally (before any early return) so the first reaction added to
 * a bare bubble is seen as a change, not as initial state.
 */
@Composable
fun rememberReactionLandState(emoji: String?): ReactionLandState {
    var initialized by remember { mutableStateOf(false) }
    var seen by remember { mutableStateOf<String?>(null) }
    var trigger by remember { mutableIntStateOf(0) }
    var kind by remember { mutableStateOf(ReactionLandKind.Plain) }
    val progress = remember { Animatable(0f) }

    LaunchedEffect(emoji) {
        when {
            !initialized -> {
                initialized = true
                seen = emoji
            }
            emoji != null && emoji != seen -> {
                seen = emoji
                kind = reactionLandKind(emoji)
                trigger++
            }
            else -> seen = emoji
        }
    }
    LaunchedEffect(trigger) {
        if (trigger > 0) {
            progress.snapTo(0f)
            progress.animateTo(1f, RelayMotion.slowSpatial())
        }
    }
    return ReactionLandState(progress = progress.value, kind = kind)
}

/**
 * Badge offset in dp at [progress]: starts up and toward the bubble's
 * centre (the quick bar floats over the bubble, so the emoji reads as
 * arcing down from it to the corner) and settles at the corner, with a
 * small extra lift mid-arc.
 */
fun reactionLandOffsetDp(progress: Float, isOutgoing: Boolean): Pair<Float, Float> {
    // At rest the badge sits exactly on the corner: sin(PI) in
    // Float leaves a ~1e-6 residue, so the settled state is
    // exact rather than a hair off the corner.
    if (progress >= 1f) return 0f to 0f
    val p = progress.coerceIn(0f, 1f)
    // Smoothstep travel: gentle departure and arrival, so the badge
    // glides along the arc instead of jerking off the start point.
    val remaining = 1f - p * p * (3f - 2f * p)
    val towardCentre = if (isOutgoing) ARC_START_X_DP else -ARC_START_X_DP
    val x = towardCentre * remaining
    val lift = sin(PI.toFloat() * p) * ARC_LIFT_DP
    val y = -ARC_START_Y_DP * remaining - lift
    return x to y
}

/**
 * Badge scale at [progress]: grows from small, peaks clearly past 1 as it
 * lands (the visible pop), then settles back to exactly 1. The peak is
 * explicit because the standard spring's own overshoot was too small to
 * read on device.
 */
fun reactionLandScale(progress: Float): Float {
    if (progress >= 1f) return 1f
    val p = progress.coerceIn(0f, 1f)
    val grow = LAND_START_SCALE + (1f - LAND_START_SCALE) * p
    val pop = LAND_POP * sin(PI.toFloat() * p * p)
    return grow + pop
}

/** Badge rotation in degrees: thumbs tilt, laugh shakes, the rest stay level. */
fun reactionLandRotation(progress: Float, kind: ReactionLandKind): Float {
    // Exact rest, like the offset: -tilt * 0 is -0.0f.
    if (progress >= 1f) return 0f
    val remaining = (1f - progress).coerceIn(0f, 1f)
    return when (kind) {
        ReactionLandKind.Thumbs -> -THUMBS_TILT_DEGREES * remaining
        ReactionLandKind.Laugh ->
            sin(progress.coerceIn(0f, 1f) * LAUGH_SHAKE_CYCLES * 2f * PI.toFloat()) *
                LAUGH_SHAKE_DEGREES * remaining
        else -> 0f
    }
}

/** Bubble scale while the reaction lands: one gentle pulse, back to 1 at rest. */
fun reactionBubblePulseScale(progress: Float): Float =
    1f + BUBBLE_PULSE * sin(PI.toFloat() * progress.coerceIn(0f, 1f))

/** Transform for the badge itself while it lands; identity at rest. */
@Composable
fun Modifier.reactionLandBadge(state: ReactionLandState, isOutgoing: Boolean): Modifier {
    if (state.progress == 0f || state.progress == 1f) return this
    val density = LocalDensity.current
    val (offsetXDp, offsetYDp) = reactionLandOffsetDp(state.progress, isOutgoing)
    val scale = reactionLandScale(state.progress)
    val rotation = reactionLandRotation(state.progress, state.kind)
    val alpha = (state.progress * 3f).coerceIn(0f, 1f)
    return this.graphicsLayer {
        translationX = with(density) { offsetXDp.dp.toPx() }
        translationY = with(density) { offsetYDp.dp.toPx() }
        scaleX = scale
        scaleY = scale
        rotationZ = rotation
        this.alpha = alpha
    }
}

/** Transform for the bubble content: the landing pulse; identity at rest. */
fun Modifier.reactionLandBubble(state: ReactionLandState): Modifier {
    if (!state.active) return this
    val scale = reactionBubblePulseScale(state.progress)
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Tiny hearts bursting out of the badge as a heart reaction lands.
 * [modifier] positions the burst centre where the badge sits; the hearts
 * spread and fade with [ReactionLandState.progress]. Renders nothing for
 * other kinds or at rest.
 */
@Composable
fun ReactionHeartBurst(state: ReactionLandState, modifier: Modifier = Modifier) {
    if (state.kind != ReactionLandKind.Heart || !state.active) return
    val p = state.progress.coerceIn(0f, 1f)
    // Ease-out spread with the fade held back: hearts stay readable
    // while they travel instead of fading as fast as they move.
    val spread = 1f - (1f - p) * (1f - p)
    val fade = ((1f - p) / 0.45f).coerceIn(0f, 1f)
    Box(modifier = modifier) {
        BURST_HEARTS.forEach { (dxDp, dyDp, sizeSp) ->
            Text(
                text = "❤️",
                fontSize = sizeSp.sp,
                modifier = Modifier
                    .offset(x = (dxDp * spread).dp, y = (dyDp * spread).dp)
                    .graphicsLayer {
                        alpha = fade
                        val heartScale = 0.6f + 0.4f * spread
                        scaleX = heartScale
                        scaleY = heartScale
                    },
            )
        }
    }
}

private const val ARC_START_X_DP = 44f
private const val ARC_START_Y_DP = 56f
private const val ARC_LIFT_DP = 18f
private const val LAND_START_SCALE = 0.25f
private const val LAND_POP = 0.38f
private const val THUMBS_TILT_DEGREES = 28f
private const val LAUGH_SHAKE_DEGREES = 16f
private const val LAUGH_SHAKE_CYCLES = 2.5f
private const val BUBBLE_PULSE = 0.035f

/** Burst heart endpoints (dx dp, dy dp, size sp) relative to the badge. */
private val BURST_HEARTS = listOf(
    Triple(-40f, -44f, 16f),
    Triple(-14f, -64f, 19f),
    Triple(16f, -58f, 15f),
    Triple(42f, -38f, 17f),
    Triple(-30f, -20f, 13f),
    Triple(30f, -16f, 14f),
    Triple(0f, -36f, 12f),
)
