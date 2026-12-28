/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — good morning screen effect in the conversation
 * when a message is sent or received containing one of the trigger
 * phrases from the effect she supplied ("Good morning", "GM",
 * "Morning", "Rise and shine", "Top of the morning", "Wake up",
 * "Have a great day", "Good day"), ported from that canvas effect to
 * native Compose drawing: a golden sunrise with a smooth, seamless
 * radial glow (her updated file drops the rotating sunbeam rays),
 * peach-lit drifting clouds, gliding birds, warm light motes, and dew
 * bokeh orbs.
 *
 * Same rules as the fireworks effect: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch, and plays for a message sent or received
 * while the thread is open, and once on opening for an unread
 * match — never a replay.
 */
private val GOOD_MORNING_TRIGGERS = listOf(
    "good morning",
    "gm",
    "morning",
    "rise and shine",
    "top of the morning",
    "wake up",
    "have a great day",
    "good day",
)

/** True when [body] contains a good morning trigger as whole words. */
fun goodMorningTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return GOOD_MORNING_TRIGGERS.any { padded.contains(" $it ") }
}

private const val CLOUD_COUNT = 6
private const val BIRD_COUNT = 6
private const val MOTE_COUNT = 38
private const val BOKEH_COUNT = 12
private const val EFFECT_MS = 5_600L
private const val FADE_IN_MS = 700L
private const val FADE_OUT_MS = 1_200L
private const val RISE_MS = 2_200L
private const val SUN_INTENSITY = 0.85f

private class MorningCloud(
    val startX: Float,
    val y: Float,
    val scale: Float,
    val vx: Float,
    val alpha: Float,
)

private class SkyBird(
    val startX: Float,
    val y: Float,
    val vx: Float,
    val size: Float,
    val flapPhase: Float,
    val flapSpeed: Float,
    val bobPhase: Float,
)

private class LightMote(
    val x: Float,
    val startY: Float,
    val size: Float,
    val vy: Float,
    val swayAmp: Float,
    val phase: Float,
    val twinkleSpeed: Float,
    val isStar: Boolean,
    val color: Color,
)

private class DewOrb(
    val x: Float,
    val startY: Float,
    val radius: Float,
    val vy: Float,
    val phase: Float,
    val alpha: Float,
)

private class MorningScene(
    val clouds: List<MorningCloud>,
    val birds: List<SkyBird>,
    val motes: List<LightMote>,
    val orbs: List<DewOrb>,
)

private fun makeMorningScene(seed: Long): MorningScene {
    val random = Random(seed)
    val clouds = List(CLOUD_COUNT) {
        val dir = if (random.nextFloat() < 0.85f) 1f else -1f
        MorningCloud(
            startX = random.nextFloat() * 1.3f - 0.15f,
            y = 0.1f + random.nextFloat() * 0.42f,
            scale = 0.7f + random.nextFloat() * 0.75f,
            vx = (0.32f + random.nextFloat() * 0.42f) * dir,
            alpha = 0.35f + random.nextFloat() * 0.38f,
        )
    }
    val birds = List(BIRD_COUNT) {
        val dir = if (random.nextFloat() < 0.7f) 1f else -1f
        SkyBird(
            startX = random.nextFloat(),
            y = 0.14f + random.nextFloat() * 0.34f,
            vx = (0.9f + random.nextFloat() * 0.85f) * dir,
            size = 6f + random.nextFloat() * 5.5f,
            flapPhase = random.nextFloat() * (2 * PI).toFloat(),
            flapSpeed = 0.08f + random.nextFloat() * 0.05f,
            bobPhase = random.nextFloat() * (2 * PI).toFloat(),
        )
    }
    val motes = List(MOTE_COUNT) {
        LightMote(
            x = random.nextFloat(),
            startY = random.nextFloat(),
            size = 1.6f + random.nextFloat() * 3.8f,
            vy = 0.45f + random.nextFloat() * 0.95f,
            swayAmp = 0.35f + random.nextFloat() * 0.9f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.04f + random.nextFloat() * 0.05f,
            isStar = random.nextFloat() < 0.35f,
            color = if (random.nextFloat() < 0.5f) Color(0xFFFFE58F) else Color(0xFFFDBA74),
        )
    }
    val orbs = List(BOKEH_COUNT) {
        DewOrb(
            x = random.nextFloat(),
            startY = 0.62f + random.nextFloat() * 0.38f,
            radius = 12f + random.nextFloat() * 24f,
            vy = 0.25f + random.nextFloat() * 0.45f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            alpha = 0.08f + random.nextFloat() * 0.14f,
        )
    }
    return MorningScene(clouds, birds, motes, orbs)
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides
 * when it plays; each new non-zero [playToken] plays it
 * once and seeds the scene.
 */
@Composable
fun GoodMorningOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(EFFECT_MS) }

    // The host decides when this plays (live arrival or an
    // unread match on opening); a new token restarts it.
    LaunchedEffect(playToken) {
        if (playToken != 0L && playToken != playSeed) {
            playSeed = playToken
            elapsedMs = 0L
        }
    }
    LaunchedEffect(playSeed) {
        if (playSeed == 0L) return@LaunchedEffect
        val start = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            elapsedMs = now - start
            if (elapsedMs >= EFFECT_MS) break
        }
    }
    if (elapsedMs >= EFFECT_MS) return

    val scene = remember(playSeed) { makeMorningScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < FADE_IN_MS -> elapsedMs.toFloat() / FADE_IN_MS
            elapsedMs > EFFECT_MS - FADE_OUT_MS ->
                1f - (elapsedMs - (EFFECT_MS - FADE_OUT_MS)).toFloat() / FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawSunrise(frames, globalAlpha)
        scene.orbs.forEach { drawDewOrb(it, frames, globalAlpha, unit) }
        scene.clouds.forEach { drawMorningCloud(it, frames, globalAlpha, unit) }
        scene.birds.forEach { drawSkyBird(it, frames, globalAlpha, unit) }
        scene.motes.forEach { drawLightMote(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawSunrise(frames: Float, globalAlpha: Float) {
    val rise = (frames * 16.666f / RISE_MS).coerceIn(0f, 1f)
    val eased = 1f - (1f - rise) * (1f - rise) * (1f - rise)
    val sun = Offset(size.width * 0.5f, size.height * (0.98f - eased * 0.34f))
    val sunRadius = size.minDimension * 0.115f

    val pulse = 0.96f + sin(frames * 0.025f) * 0.04f

    // Wide ambient golden-peach glow.
    val ambientR = size.maxDimension * 0.72f * pulse
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFFE078).copy(alpha = 0.42f * SUN_INTENSITY * globalAlpha),
            0.32f to Color(0xFFFB923C).copy(alpha = 0.22f * SUN_INTENSITY * globalAlpha),
            0.65f to Color(0xFFF472B6).copy(alpha = 0.09f * SUN_INTENSITY * globalAlpha),
            1f to Color.Transparent,
            center = sun,
            radius = ambientR,
        ),
        radius = ambientR,
        center = sun,
        blendMode = BlendMode.Plus,
    )

    // Secondary inner corona halo for atmospheric softness.
    val coronaR = sunRadius * 2.6f * pulse
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFFEEAA).copy(alpha = 0.38f * SUN_INTENSITY * globalAlpha),
            0.5f to Color(0xFFFBA848).copy(alpha = 0.14f * SUN_INTENSITY * globalAlpha),
            1f to Color.Transparent,
            center = sun,
            radius = coronaR,
        ),
        radius = coronaR,
        center = sun,
        blendMode = BlendMode.Plus,
    )

    // Rising golden sun disc.
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFFFCE6).copy(alpha = 0.98f * SUN_INTENSITY * globalAlpha),
            0.58f to Color(0xFFFFD666).copy(alpha = 0.88f * SUN_INTENSITY * globalAlpha),
            0.88f to Color(0xFFFB923C).copy(alpha = 0.38f * SUN_INTENSITY * globalAlpha),
            1f to Color.Transparent,
            center = sun,
            radius = sunRadius * 1.15f,
        ),
        radius = sunRadius * 1.15f,
        center = sun,
        blendMode = BlendMode.Plus,
    )
}

private fun DrawScope.drawMorningCloud(
    cloud: MorningCloud,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    // Cap the width against the screen so a cloud can never span
    // half a portrait thread, whatever the aspect ratio. Kristin
    // reported the same transparent-circles look here as Good
    // Night: each puff was drawn separately, so the alpha
    // compounded where they overlapped.
    val w = minOf(130f * cloud.scale * unit, size.width * 0.36f)
    val h = w * 46f / 130f
    val span = size.width + w * 2.4f
    var x = cloud.startX * size.width + cloud.vx * frames * unit
    x = ((x + w * 1.2f) % span + span) % span - w * 1.2f
    val y = cloud.y * size.height
    val brush = Brush.verticalGradient(
        0f to Color(0xFFFFF5E6).copy(alpha = 0.88f),
        0.55f to Color(0xFFFFC6AD).copy(alpha = 0.82f),
        1f to Color(0xFFFB923C).copy(alpha = 0.68f),
        startY = y - h * 0.8f,
        endY = y + h * 0.65f,
    )
    val alpha = globalAlpha * cloud.alpha
    // One filled path for the whole cloud, like the HTML canvas.
    val path = Path().apply {
        addOval(
            Rect(
                x - w * 0.28f - h * 0.56f,
                y + h * 0.12f - h * 0.56f,
                x - w * 0.28f + h * 0.56f,
                y + h * 0.12f + h * 0.56f,
            ),
        )
        addOval(
            Rect(
                x - w * 0.05f - h * 0.72f,
                y - h * 0.18f - h * 0.72f,
                x - w * 0.05f + h * 0.72f,
                y - h * 0.18f + h * 0.72f,
            ),
        )
        addOval(
            Rect(
                x + w * 0.22f - h * 0.62f,
                y - h * 0.02f - h * 0.62f,
                x + w * 0.22f + h * 0.62f,
                y - h * 0.02f + h * 0.62f,
            ),
        )
        addOval(
            Rect(
                x + w * 0.38f - h * 0.46f,
                y + h * 0.18f - h * 0.46f,
                x + w * 0.38f + h * 0.46f,
                y + h * 0.18f + h * 0.46f,
            ),
        )
        addRoundRect(
            RoundRect(
                rect = Rect(
                    x - w * 0.38f,
                    y + h * 0.05f,
                    x - w * 0.38f + w * 0.82f,
                    y + h * 0.05f + h * 0.56f,
                ),
                cornerRadius = CornerRadius(h * 0.28f, h * 0.28f),
            ),
        )
    }
    drawPath(path, brush, alpha = alpha)
}

private fun DrawScope.drawSkyBird(bird: SkyBird, frames: Float, globalAlpha: Float, unit: Float) {
    val span = size.width + 80f * unit
    var x = bird.startX * size.width + bird.vx * frames * unit
    x = ((x + 40f * unit) % span + span) % span - 40f * unit
    val y = bird.y * size.height + sin(frames * 0.025f + bird.bobPhase) * 8f * unit
    val s = bird.size * unit
    val wing = sin(frames * bird.flapSpeed + bird.flapPhase) * s * 0.55f
    val path = Path().apply {
        moveTo(x - s, y + wing)
        quadraticTo(x - s * 0.45f, y - s * 0.55f, x, y)
        quadraticTo(x + s * 0.45f, y - s * 0.55f, x + s, y + wing)
    }
    drawPath(
        path = path,
        color = Color(0xFFFFE8C3),
        alpha = globalAlpha * 0.62f,
        style = Stroke(width = 1.8f * unit, cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawLightMote(mote: LightMote, frames: Float, globalAlpha: Float, unit: Float) {
    val travel = mote.vy * frames * unit
    val span = size.height + 40f * unit
    var y = mote.startY * size.height - travel
    y = ((y + 20f * unit) % span + span) % span - 20f * unit
    val x = mote.x * size.width + sin(frames * 0.02f + mote.phase) * mote.swayAmp * 10f * unit
    val twinkle = 0.35f + 0.65f * abs(sin(frames * mote.twinkleSpeed + mote.phase))
    val alpha = globalAlpha * twinkle * (0.4f + SUN_INTENSITY * 0.7f).coerceAtMost(1f)
    if (alpha <= 0.02f) return
    if (mote.isStar) {
        val s = mote.size * 1.9f * unit
        val path = Path().apply {
            moveTo(x, y - s)
            quadraticTo(x, y, x + s, y)
            quadraticTo(x, y, x, y + s)
            quadraticTo(x, y, x - s, y)
            quadraticTo(x, y, x, y - s)
            close()
        }
        drawPath(path, mote.color, alpha = alpha)
    } else {
        drawCircle(mote.color, radius = mote.size * unit, center = Offset(x, y), alpha = alpha)
    }
}

private fun DrawScope.drawDewOrb(orb: DewOrb, frames: Float, globalAlpha: Float, unit: Float) {
    val y = orb.startY * size.height - orb.vy * frames * unit
    if (y < size.height * 0.42f) return
    val x = orb.x * size.width + sin(frames * 0.015f + orb.phase) * 12f * unit
    val radius = orb.radius * unit
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFFEDBE).copy(alpha = 0.9f),
            0.6f to Color(0xFFFB923C).copy(alpha = 0.35f),
            1f to Color.Transparent,
            center = Offset(x, y),
            radius = radius,
        ),
        radius = radius,
        center = Offset(x, y),
        alpha = globalAlpha * orb.alpha * SUN_INTENSITY,
    )
}
