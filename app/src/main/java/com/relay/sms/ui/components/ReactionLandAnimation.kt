/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Kristin 2026-12-26 — reaction landing animation, tried after seeing how
 * much motion Google Messages gives reactions.
 *
 * Kristin 2026-12-27 device videos, twice: the first version read as a
 * quick jump/jerk; the strengthened version's heart burst was the only
 * decent one and still too fast, while thumbs/laugh/plain just arced in
 * ("meh"). What she liked elsewhere (muse.ai) is the emoji LANDING and
 * things bursting out of it in all directions. So the animation is now
 * two beats over a deliberately slower [REACTION_LAND_DURATION_MS]:
 *
 * 1. Travel (first [LAND_AT] of progress): the badge arcs down from over
 *    the bubble to its corner, growing as it comes.
 * 2. Landing (the rest): the badge pops past full size and settles, the
 *    bubble pulses once, and small copies burst out of the badge in
 *    every direction — tiny hearts for a heart, tiny thumbs for a thumb,
 *    tiny laughing faces for a laugh, sparkles for everything else.
 *    Thumbs also tilt into the landing, a laugh shakes through it.
 *
 * Progress is a linear tween and every curve is shaped in the pure
 * functions below, so the two beats keep their proportions however the
 * duration is tuned. This is the one expressive moment Kristin asked
 * for; the rest of the app stays Material standard (see RelayMotion).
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
    /** 0 = not started, 1 = landed and settled. */
    val progress: Float,
    val kind: ReactionLandKind,
    /** The emoji that landed; picks the burst glyph for thumbs. */
    val emoji: String? = null,
) {
    val active: Boolean get() = progress > 0f && progress < 1f
}

/**
 * Tracks [emoji] across recompositions and runs the landing animation
 * when it changes to a new non-null value after first composition. Must
 * be called unconditionally (before any early return) so the first
 * reaction added to a bare bubble is seen as a change, not as initial
 * state.
 */
@Composable
fun rememberReactionLandState(emoji: String?): ReactionLandState {
    var initialized by remember { mutableStateOf(false) }
    var seen by remember { mutableStateOf<String?>(null) }
    var trigger by remember { mutableIntStateOf(0) }
    var kind by remember { mutableStateOf(ReactionLandKind.Plain) }
    var landedEmoji by remember { mutableStateOf<String?>(null) }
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
                landedEmoji = emoji
                trigger++
            }
            else -> seen = emoji
        }
    }
    LaunchedEffect(trigger) {
        if (trigger > 0) {
            progress.snapTo(0f)
            progress.animateTo(
                1f,
                tween(REACTION_LAND_DURATION_MS, easing = LinearEasing),
            )
        }
    }
    return ReactionLandState(progress = progress.value, kind = kind, emoji = landedEmoji)
}

/** Travel beat: 0 at the arc start, 1 the moment the badge lands. */
fun reactionLandTravel(progress: Float): Float {
    val p = (progress / LAND_AT).coerceIn(0f, 1f)
    // Smoothstep: gentle departure and arrival, so the badge glides
    // along the arc instead of jerking off the start point.
    return p * p * (3f - 2f * p)
}

/** Landing beat: 0 until the badge lands, then 0→1 as the burst plays. */
fun reactionBurstPhase(progress: Float): Float =
    ((progress - LAND_AT) / (1f - LAND_AT)).coerceIn(0f, 1f)

/**
 * Badge offset in dp at [progress]: starts up and toward the bubble's
 * centre (the quick bar floats over the bubble, so the emoji reads as
 * arcing down from it to the corner), reaches the corner exactly at
 * [LAND_AT] and stays there through the burst, with a small extra lift
 * mid-arc.
 */
fun reactionLandOffsetDp(progress: Float, isOutgoing: Boolean): Pair<Float, Float> {
    if (progress >= LAND_AT) return 0f to 0f
    val travel = reactionLandTravel(progress)
    val remaining = 1f - travel
    val towardCentre = if (isOutgoing) ARC_START_X_DP else -ARC_START_X_DP
    val x = towardCentre * remaining
    val lift = sin(PI.toFloat() * travel) * ARC_LIFT_DP
    val y = -ARC_START_Y_DP * remaining - lift
    return x to y
}

/**
 * Badge scale at [progress]: grows from small to full size as it travels,
 * then pops clearly past 1 on landing and settles back to exactly 1 as
 * the burst fades.
 */
fun reactionLandScale(progress: Float): Float {
    if (progress >= 1f) return 1f
    if (progress < LAND_AT) {
        val travel = reactionLandTravel(progress)
        return LAND_START_SCALE + (1f - LAND_START_SCALE) * travel
    }
    val burst = reactionBurstPhase(progress)
    return 1f + LAND_POP * sin(PI.toFloat() * burst)
}

/**
 * Badge rotation in degrees: a thumb tilts into the landing and rights
 * itself through the burst; a laugh shakes through the burst; the rest
 * stay level.
 */
fun reactionLandRotation(progress: Float, kind: ReactionLandKind): Float {
    if (progress >= 1f) return 0f
    return when (kind) {
        ReactionLandKind.Thumbs ->
            -THUMBS_TILT_DEGREES * (1f - reactionBurstPhase(progress))
        ReactionLandKind.Laugh -> {
            val burst = reactionBurstPhase(progress)
            sin(burst * LAUGH_SHAKE_CYCLES * 2f * PI.toFloat()) *
                LAUGH_SHAKE_DEGREES * (1f - burst)
        }
        else -> 0f
    }
}

/** Bubble scale: one gentle pulse centred on the landing, 1 at rest. */
fun reactionBubblePulseScale(progress: Float): Float {
    if (progress <= 0f || progress >= 1f) return 1f
    // Peaks at the landing moment, not mid-flight.
    val centred = sin(PI.toFloat() * progress.coerceIn(0f, 1f) / (2f * LAND_AT))
    return 1f + BUBBLE_PULSE * centred.coerceIn(0f, 1f)
}

/** Transform for the badge itself while it lands; identity at rest. */
@Composable
fun Modifier.reactionLandBadge(state: ReactionLandState, isOutgoing: Boolean): Modifier {
    if (!state.active) return this
    val density = LocalDensity.current
    val (offsetXDp, offsetYDp) = reactionLandOffsetDp(state.progress, isOutgoing)
    val scale = reactionLandScale(state.progress)
    val rotation = reactionLandRotation(state.progress, state.kind)
    val alpha = (state.progress * 4f).coerceIn(0f, 1f)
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

/** One burst particle's endpoint: dx/dy in dp from the badge, size in sp. */
data class ReactionBurstParticle(val dxDp: Float, val dyDp: Float, val sizeSp: Float)

/**
 * Burst endpoints for [kind]: a ring in ALL directions (Kristin
 * 2026-12-27 — things come out of the landed emoji every way, not just
 * upward), radii and sizes varied so it reads as a burst, not a halo.
 * Plain reactions get a smaller, sparser ring of sparkles.
 */
fun reactionBurstParticles(kind: ReactionLandKind): List<ReactionBurstParticle> {
    val count = if (kind == ReactionLandKind.Plain) PLAIN_BURST_COUNT else BURST_COUNT
    return (0 until count).map { index ->
        // Even ring, rotated a touch per kind so flavours don't share a
        // silhouette; radius/size cycle so neighbours differ.
        val angle = (index.toFloat() / count) * 2f * PI.toFloat() +
            kind.ordinal * BURST_KIND_ROTATION
        val radius = BURST_RADII_DP[index % BURST_RADII_DP.size]
        ReactionBurstParticle(
            dxDp = cos(angle) * radius,
            dyDp = sin(angle) * radius,
            sizeSp = BURST_SIZES_SP[index % BURST_SIZES_SP.size],
        )
    }
}

/** Glyph the burst throws for [state]: copies of the flavour, sparkles otherwise. */
fun reactionBurstGlyph(state: ReactionLandState): String = when (state.kind) {
    ReactionLandKind.Heart -> "❤️"
    ReactionLandKind.Laugh -> "😂"
    ReactionLandKind.Thumbs -> if (state.emoji?.contains("👎") == true) "👎" else "👍"
    ReactionLandKind.Plain -> "✨"
}

/**
 * Particles bursting out of the badge as the reaction lands.
 * [modifier] positions the burst centre where the badge sits; nothing
 * shows during the travel beat — the burst starts on landing, spreads
 * in all directions and fades as the badge settles.
 */
@Composable
fun ReactionLandBurst(state: ReactionLandState, modifier: Modifier = Modifier) {
    if (!state.active) return
    val burst = reactionBurstPhase(state.progress)
    if (burst <= 0f) return
    // Ease-out spread with the fade held back: particles stay readable
    // while they travel instead of fading as fast as they move.
    val spread = 1f - (1f - burst) * (1f - burst)
    val fade = ((1f - burst) / 0.5f).coerceIn(0f, 1f)
    val glyph = reactionBurstGlyph(state)
    Box(modifier = modifier) {
        reactionBurstParticles(state.kind).forEach { particle ->
            Text(
                text = glyph,
                fontSize = particle.sizeSp.sp,
                modifier = Modifier
                    .offset(
                        x = (particle.dxDp * spread).dp,
                        y = (particle.dyDp * spread).dp,
                    )
                    .graphicsLayer {
                        alpha = fade
                        val particleScale = 0.5f + 0.5f * spread
                        scaleX = particleScale
                        scaleY = particleScale
                    },
            )
        }
    }
}

/**
 * Whole landing, travel + burst. Kristin 2026-12-27: the spring version
 * was over before it registered and even the strengthened heart burst
 * was too fast — a full second lets both beats read.
 */
const val REACTION_LAND_DURATION_MS = 1000

/** Fraction of progress spent travelling; the badge lands here. */
const val LAND_AT = 0.5f

private const val ARC_START_X_DP = 44f
private const val ARC_START_Y_DP = 56f
private const val ARC_LIFT_DP = 18f
private const val LAND_START_SCALE = 0.25f
private const val LAND_POP = 0.24f
private const val THUMBS_TILT_DEGREES = 28f
private const val LAUGH_SHAKE_DEGREES = 16f
private const val LAUGH_SHAKE_CYCLES = 2f
private const val BUBBLE_PULSE = 0.035f
private const val BURST_COUNT = 10
private const val PLAIN_BURST_COUNT = 8
private const val BURST_KIND_ROTATION = 0.35f
private val BURST_RADII_DP = listOf(46f, 34f, 52f, 38f, 44f)
private val BURST_SIZES_SP = listOf(15f, 12f, 17f, 13f, 14f)
