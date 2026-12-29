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
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Good Friday screen effect, separate from
 * both the Easter and Resurrection Day effects: no Easter or
 * resurrection wording triggers this one, and none of these
 * phrases trigger those. Triggers are the phrases from the effect
 * she supplied ("Blessed Good Friday", "Good Friday", "Holy
 * Friday", "The cross", "It is finished", or the cross emoji).
 * Ported from her canvas effect to native Compose drawing: a
 * wooden cross on a quiet dusk hillside, a smooth amber-and-violet
 * radial glow behind it, slowly drifting dusk clouds, and gentle
 * rising gold light motes.
 *
 * Same rules as the other keyword effects: purely decorative,
 * never intercepts touches, carries no semantics, respects the
 * system reduce-motion switch and the Appearance message-effects
 * toggle, and plays for a message sent or received while the
 * thread is open, and once on opening for an unread match —
 * never a replay.
 */
private val GOOD_FRIDAY_TRIGGERS = listOf(
    "blessed good friday",
    "good friday",
    "holy friday",
    "the cross",
    "it is finished",
)

/** True when [body] contains a Good Friday trigger as whole words. */
fun goodFridayTrigger(body: String): Boolean {
    if (body.contains("✝️")) return true
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return GOOD_FRIDAY_TRIGGERS.any { padded.contains(" $it ") }
}

private const val GOOD_FRIDAY_CLOUD_COUNT = 5
private const val GOOD_FRIDAY_MOTE_COUNT = 24
private const val GOOD_FRIDAY_EFFECT_MS = 6_800L
private const val GOOD_FRIDAY_FADE_IN_MS = 800L
private const val GOOD_FRIDAY_FADE_OUT_MS = 1_400L
private const val GOOD_FRIDAY_GLOW = 0.85f

private class DuskCloud(
    val startX: Float,
    val y: Float,
    val scale: Float,
    val vx: Float,
    val alpha: Float,
)

private class GoodFridayMote(
    val x: Float,
    val startY: Float,
    val radius: Float,
    val vy: Float,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class GoodFridayScene(
    val clouds: List<DuskCloud>,
    val motes: List<GoodFridayMote>,
)

private fun makeGoodFridayScene(seed: Long): GoodFridayScene {
    val random = Random(seed)
    val clouds = List(GOOD_FRIDAY_CLOUD_COUNT) {
        DuskCloud(
            startX = random.nextFloat() * 1.3f - 0.15f,
            y = 0.14f + random.nextFloat() * 0.36f,
            scale = 0.75f + random.nextFloat() * 0.75f,
            vx = 0.22f + random.nextFloat() * 0.24f,
            alpha = 0.22f + random.nextFloat() * 0.25f,
        )
    }
    val motes = List(GOOD_FRIDAY_MOTE_COUNT) {
        GoodFridayMote(
            x = random.nextFloat(),
            startY = random.nextFloat(),
            radius = 1.6f + random.nextFloat() * 3.0f,
            vy = 0.28f + random.nextFloat() * 0.55f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.03f + random.nextFloat() * 0.04f,
        )
    }
    return GoodFridayScene(clouds, motes)
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides
 * when it plays; each new non-zero [playToken] plays it
 * once and seeds the scene.
 */
@Composable
fun GoodFridayOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(GOOD_FRIDAY_EFFECT_MS) }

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
            if (elapsedMs >= GOOD_FRIDAY_EFFECT_MS) break
        }
    }
    if (elapsedMs >= GOOD_FRIDAY_EFFECT_MS) return

    val scene = remember(playSeed) { makeGoodFridayScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < GOOD_FRIDAY_FADE_IN_MS ->
                elapsedMs.toFloat() / GOOD_FRIDAY_FADE_IN_MS
            elapsedMs > GOOD_FRIDAY_EFFECT_MS - GOOD_FRIDAY_FADE_OUT_MS ->
                1f - (elapsedMs - (GOOD_FRIDAY_EFFECT_MS - GOOD_FRIDAY_FADE_OUT_MS))
                    .toFloat() / GOOD_FRIDAY_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        // Drifting dusk clouds behind the cross, then the cross,
        // hillside and glow, then the rising motes — her order.
        scene.clouds.forEach { drawDuskCloud(it, frames, globalAlpha, unit) }
        drawGoodFridayScene(frames, globalAlpha)
        scene.motes.forEach { drawGoodFridayMote(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawDuskCloud(
    cloud: DuskCloud,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    // Cap the width against the screen so a cloud can never span
    // half a portrait thread, whatever the aspect ratio (the
    // Good Morning / Good Night cloud fix).
    val w = minOf(150f * cloud.scale * unit, size.width * 0.36f)
    val h = w * 46f / 150f
    val span = size.width + w * 2.4f
    var x = cloud.startX * size.width + cloud.vx * frames * unit
    x = ((x + w * 1.2f) % span + span) % span - w * 1.2f
    val y = cloud.y * size.height
    val brush = Brush.verticalGradient(
        0f to Color(0xFFC4B5FD).copy(alpha = 0.38f),
        0.6f to Color(0xFF583E5C).copy(alpha = 0.55f),
        1f to Color(0xFF2A2230).copy(alpha = 0.58f),
        startY = y - h * 0.8f,
        endY = y + h * 0.65f,
    )
    // Her alphas are tuned for a dark preview stage; doubled here
    // so the clouds still read over a light thread, as with the
    // Good Night clouds.
    val alpha = globalAlpha * cloud.alpha * 2f
    // One filled path for the whole cloud, like the HTML canvas:
    // drawing each puff separately compounds the alpha where they
    // overlap and turns the cloud into transparent stacked discs.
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

private fun DrawScope.drawGoodFridayMote(
    mote: GoodFridayMote,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val twinkle = 0.25f + 0.75f * abs(sin(frames * mote.twinkleSpeed + mote.phase))
    val alpha = twinkle * globalAlpha *
        (0.3f + GOOD_FRIDAY_GLOW * 0.65f).coerceAtMost(1f)
    if (alpha <= 0.02f) return
    val span = size.height + 40f * unit
    var y = mote.startY * size.height - mote.vy * frames * unit
    y = ((y + 20f * unit) % span + span) % span - 20f * unit
    val x = mote.x * size.width + sin(frames * 0.018f + mote.phase) * 12f * unit
    // Soft amber halo standing in for her canvas shadow blur.
    drawCircle(
        color = Color(0xFFF59E0B).copy(alpha = 0.3f),
        radius = mote.radius * 2.4f * unit,
        center = Offset(x, y),
        alpha = alpha,
    )
    drawCircle(
        Color(0xFFFDE68A),
        radius = mote.radius * unit,
        center = Offset(x, y),
        alpha = alpha,
    )
}

private fun DrawScope.drawGoodFridayScene(
    frames: Float,
    globalAlpha: Float,
) {
    val cx = size.width * 0.5f
    val baseY = size.height
    // Her file scales by min(width / 520, height / 600, 1.32) in
    // CSS pixels; minDimension / 520 keeps the same proportion of
    // a portrait phone or tablet thread.
    val scale = size.minDimension / 520f
    val hillPeakY = baseY - 108f * scale
    val crossBaseY = hillPeakY + 12f * scale
    val crossH = 210f * scale
    val postW = 22f * scale
    val beamW = 132f * scale
    val beamH = 20f * scale
    val beamCenterY = crossBaseY - crossH * 0.68f
    val pulse = 0.96f + sin(frames * 0.02f) * 0.04f

    // Full-canvas seamless dusk amber and muted violet glow,
    // centred on the crossbeam — no hard clipping or harsh rays.
    val glowR = size.maxDimension * 0.64f * pulse
    drawRect(
        brush = Brush.radialGradient(
            0f to Color(0xFFFEE296)
                .copy(alpha = 0.34f * GOOD_FRIDAY_GLOW * globalAlpha),
            0.28f to Color(0xFFD97706)
                .copy(alpha = 0.18f * GOOD_FRIDAY_GLOW * globalAlpha),
            0.58f to Color(0xFF6B21A8)
                .copy(alpha = 0.09f * GOOD_FRIDAY_GLOW * globalAlpha),
            1f to Color.Transparent,
            center = Offset(cx, beamCenterY),
            radius = glowR,
        ),
        blendMode = BlendMode.Plus,
    )

    // Wooden cross: one unified outline path so no lines overlap
    // in the centre, warm wood gradient, single amber rim light.
    val xL = cx - postW / 2f
    val xR = cx + postW / 2f
    val yT = crossBaseY - crossH
    val bL = cx - beamW / 2f
    val bR = cx + beamW / 2f
    val bT = beamCenterY - beamH / 2f
    val bB = beamCenterY + beamH / 2f
    val cross = Path().apply {
        moveTo(xL, yT)
        lineTo(xR, yT)
        lineTo(xR, bT)
        lineTo(bR, bT)
        lineTo(bR, bB)
        lineTo(xR, bB)
        lineTo(xR, crossBaseY)
        lineTo(xL, crossBaseY)
        lineTo(xL, bB)
        lineTo(bL, bB)
        lineTo(bL, bT)
        lineTo(xL, bT)
        close()
    }
    drawPath(
        path = cross,
        brush = Brush.linearGradient(
            0f to Color(0xFF463022),
            0.5f to Color(0xFF3A261B),
            1f to Color(0xFF241812),
            start = Offset(xL, yT),
            end = Offset(xR, crossBaseY),
        ),
        alpha = globalAlpha,
    )
    drawPath(
        path = cross,
        color = Color(0xFFFDE68A).copy(alpha = 0.38f * GOOD_FRIDAY_GLOW),
        style = Stroke(
            width = (1.8f * scale).coerceAtLeast(1f),
            join = StrokeJoin.Round,
        ),
        alpha = globalAlpha,
    )

    // Soft distant hillside silhouette, drawn over the foot of
    // the cross so it stands planted in the hill, as in her file.
    val farHill = Path().apply {
        moveTo(0f, baseY)
        lineTo(0f, baseY - 38f * scale)
        quadraticTo(
            size.width * 0.28f,
            baseY - 92f * scale,
            size.width * 0.56f,
            baseY - 62f * scale,
        )
        quadraticTo(
            size.width * 0.82f,
            baseY - 98f * scale,
            size.width,
            baseY - 40f * scale,
        )
        lineTo(size.width, baseY)
        close()
    }
    drawPath(
        path = farHill,
        brush = Brush.verticalGradient(
            0f to Color(0xFF372D3A).copy(alpha = 0.72f),
            1f to Color(0xFF18151A).copy(alpha = 0.92f),
            startY = hillPeakY - 20f * scale,
            endY = baseY,
        ),
        alpha = globalAlpha,
    )

    // Foreground hillside cradling the base of the cross.
    val nearHill = Path().apply {
        moveTo(0f, baseY)
        lineTo(0f, baseY - 22f * scale)
        quadraticTo(cx * 0.52f, hillPeakY - 4f * scale, cx, hillPeakY)
        quadraticTo(cx * 1.48f, hillPeakY - 4f * scale, size.width, baseY - 20f * scale)
        lineTo(size.width, baseY)
        close()
    }
    drawPath(
        path = nearHill,
        brush = Brush.verticalGradient(
            0f to Color(0xFF2B2420),
            0.55f to Color(0xFF1D1917),
            1f to Color(0xFF141210),
            startY = hillPeakY,
            endY = baseY,
        ),
        alpha = globalAlpha,
    )
}
