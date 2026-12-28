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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Happy Winter screen effect, separate from
 * Christmas, ported from the canvas effect she supplied to native
 * Compose drawing: pure mountains and snow — a seamless icy-blue
 * aura, four misty snow-capped peaks, rolling snowdrifts, frosted
 * evergreen pines along the lower edges, and 120 falling snowflakes
 * in dust, bokeh and six-point crystal layers. Triggers are every
 * keyword/phrase in her file ("Happy Winter", "Winter Wonderland",
 * "Snow Day", "Let it snow", "It's snowing", "winter", "snow").
 * Bare "snow" was removed from the Christmas effect so snow wording
 * plays Winter only and the two never fire together; Christmas
 * keeps its Christmas/holiday phrases.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays for a message sent or received while the thread is open,
 * and once on opening for an unread match — never a replay.
 */
private val WINTER_TRIGGERS = listOf(
    "happy winter",
    "winter wonderland",
    "snow day",
    "let it snow",
    "it s snowing",
    "winter",
    "snow",
)

/** True when [body] contains a Winter trigger as whole words. */
fun winterTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return WINTER_TRIGGERS.any { padded.contains(" $it ") }
}

private const val WINTER_SNOW_COUNT = 120
private const val WINTER_EFFECT_MS = 6_500L
private const val WINTER_FADE_IN_MS = 700L
private const val WINTER_FADE_OUT_MS = 1_300L

private enum class WinterSnowKind { DUST, BOKEH, CRYSTAL }

private class WinterSnow(
    val startX: Float,
    val startY: Float,
    val kind: WinterSnowKind,
    val radius: Float,
    val fallPerFrame: Float,
    val alpha: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
)

private fun makeWinterSnow(seed: Long): List<WinterSnow> {
    val random = Random(seed)
    return List(WINTER_SNOW_COUNT) {
        val roll = random.nextFloat()
        val kind = when {
            roll < 0.48f -> WinterSnowKind.DUST
            roll < 0.78f -> WinterSnowKind.BOKEH
            else -> WinterSnowKind.CRYSTAL
        }
        WinterSnow(
            startX = random.nextFloat() * 1.15f - 0.075f,
            startY = random.nextFloat(),
            kind = kind,
            radius = when (kind) {
                WinterSnowKind.DUST -> 1.2f + random.nextFloat() * 1.8f
                WinterSnowKind.BOKEH -> 3.5f + random.nextFloat() * 5.2f
                WinterSnowKind.CRYSTAL -> 6.5f + random.nextFloat() * 7.5f
            },
            fallPerFrame = when (kind) {
                WinterSnowKind.DUST -> 0.55f + random.nextFloat() * 0.7f
                WinterSnowKind.BOKEH -> 0.8f + random.nextFloat() * 0.9f
                WinterSnowKind.CRYSTAL -> 0.95f + random.nextFloat() * 1.1f
            },
            alpha = when (kind) {
                WinterSnowKind.DUST -> 0.35f + random.nextFloat() * 0.42f
                WinterSnowKind.BOKEH -> 0.25f + random.nextFloat() * 0.32f
                WinterSnowKind.CRYSTAL -> 0.65f + random.nextFloat() * 0.32f
            },
            swayAmp = 0.45f + random.nextFloat() * 1.1f,
            swayFreq = 0.012f + random.nextFloat() * 0.016f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = random.nextFloat() * 360f,
            rotSpeed = (random.nextFloat() - 0.5f) * 1.38f,
        )
    }
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides when it
 * plays; each new non-zero [playToken] plays it once and seeds the
 * scene.
 */
@Composable
fun WinterOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(WINTER_EFFECT_MS) }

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
            if (elapsedMs >= WINTER_EFFECT_MS) break
        }
    }
    if (elapsedMs >= WINTER_EFFECT_MS) return

    val snow = remember(playSeed) { makeWinterSnow(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val masterAlpha = when {
            elapsedMs < WINTER_FADE_IN_MS ->
                elapsedMs.toFloat() / WINTER_FADE_IN_MS
            elapsedMs > WINTER_EFFECT_MS - WINTER_FADE_OUT_MS ->
                1f - (elapsedMs - (WINTER_EFFECT_MS - WINTER_FADE_OUT_MS))
                    .toFloat() / WINTER_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val u = size.minDimension / 390f

        drawWinterMountains(masterAlpha, u)
        snow.forEach { drawWinterSnow(it, frames, masterAlpha, u) }
    }
}

private fun DrawScope.drawWinterMountains(masterAlpha: Float, u: Float) {
    if (masterAlpha <= 0.02f) return
    val baseY = size.height
    drawRect(
        brush = Brush.radialGradient(
            0f to Color(0xFFBAE6FD).copy(alpha = 0.26f * 0.85f * masterAlpha),
            0.45f to Color(0xFF38BDF8).copy(alpha = 0.1f * 0.85f * masterAlpha),
            1f to Color.Transparent,
            center = Offset(size.width * 0.5f, baseY - 110f * u),
            radius = max(size.width, size.height) * 0.62f,
        ),
        size = size,
    )
    val peaks = listOf(
        Triple(0.14f, 165f, 0.25f),
        Triple(0.44f, 205f, 0.30f),
        Triple(0.72f, 185f, 0.28f),
        Triple(0.94f, 150f, 0.22f),
    )
    peaks.forEach { (xf, peakH, halfWf) ->
        val x = size.width * xf
        val peakY = baseY - peakH * u
        val halfW = size.width * halfWf
        drawPath(
            Path().apply {
                moveTo(x - halfW, baseY)
                lineTo(x, peakY)
                lineTo(x + halfW, baseY)
                close()
            },
            brush = Brush.verticalGradient(
                0f to Color(0xFF94A3B8).copy(alpha = 0.46f * masterAlpha),
                0.55f to Color(0xFF475569).copy(alpha = 0.52f * masterAlpha),
                1f to Color(0xFF1E293B).copy(alpha = 0.68f * masterAlpha),
                startY = peakY,
                endY = baseY,
            ),
        )
        val capH = peakH * u * 0.36f
        val capW = halfW * 0.36f
        drawPath(
            Path().apply {
                moveTo(x, peakY)
                lineTo(x - capW, peakY + capH)
                lineTo(x - capW * 0.38f, peakY + capH * 0.74f)
                lineTo(x + capW * 0.08f, peakY + capH * 1.06f)
                lineTo(x + capW * 0.46f, peakY + capH * 0.76f)
                lineTo(x + capW, peakY + capH)
                close()
            },
            color = Color(0xFFF1F5F9).copy(alpha = 0.64f * masterAlpha),
        )
    }
    drawPath(
        Path().apply {
            moveTo(0f, baseY)
            lineTo(0f, baseY - 42f * u)
            quadraticBezierTo(size.width * 0.25f, baseY - 68f * u, size.width * 0.52f, baseY - 38f * u)
            quadraticBezierTo(size.width * 0.78f, baseY - 64f * u, size.width, baseY - 32f * u)
            lineTo(size.width, baseY)
            close()
        },
        brush = Brush.verticalGradient(
            listOf(
                Color(0xFFE2E8F0).copy(alpha = 0.44f * masterAlpha),
                Color(0xFFF8FAFC).copy(alpha = 0.68f * masterAlpha),
            ),
            startY = baseY - 70f * u,
            endY = baseY,
        ),
    )
    val pines = listOf(
        floatArrayOf(0.05f, 72f, 38f, 18f),
        floatArrayOf(0.11f, 52f, 28f, 14f),
        floatArrayOf(0.16f, 42f, 24f, 12f),
        floatArrayOf(0.85f, 48f, 26f, 14f),
        floatArrayOf(0.91f, 66f, 36f, 16f),
        floatArrayOf(0.96f, 54f, 30f, 13f),
    )
    pines.forEach { pine ->
        val x = size.width * pine[0]
        val h = pine[1] * u
        val w = pine[2] * u
        val yBase = baseY - pine[3] * u
        repeat(3) { i ->
            val top = yBase - h + i * h * 0.25f
            val bot = top + h * 0.45f
            val hw = w * 0.34f + i * w * 0.16f
            drawPath(
                Path().apply {
                    moveTo(x, top)
                    lineTo(x - hw, bot)
                    lineTo(x + hw, bot)
                    close()
                },
                color = Color(0xFF1E3A48).copy(alpha = 0.85f * masterAlpha),
            )
            drawPath(
                Path().apply {
                    moveTo(x, top)
                    lineTo(x - hw * 0.44f, top + (bot - top) * 0.38f)
                    quadraticBezierTo(x, top + (bot - top) * 0.24f, x + hw * 0.44f, top + (bot - top) * 0.38f)
                    close()
                },
                color = Color(0xFFF1F5F9).copy(alpha = 0.72f * masterAlpha),
            )
        }
    }
    drawPath(
        Path().apply {
            moveTo(0f, baseY)
            lineTo(0f, baseY - 12f * u)
            quadraticBezierTo(size.width * 0.32f, baseY - 24f * u, size.width * 0.65f, baseY - 10f * u)
            quadraticBezierTo(size.width * 0.86f, baseY - 20f * u, size.width, baseY - 9f * u)
            lineTo(size.width, baseY)
            close()
        },
        color = Color(0xFFF8FAFC).copy(alpha = 0.58f * masterAlpha),
    )
}

private fun DrawScope.drawWinterSnow(
    snow: WinterSnow,
    frames: Float,
    masterAlpha: Float,
    u: Float,
) {
    val alpha = snow.alpha * masterAlpha
    if (alpha <= 0.01f) return
    val y = (snow.startY * size.height + snow.fallPerFrame * u * frames)
        .mod(size.height + 48f * u) - 24f * u
    val x = snow.startX * size.width +
        sin(frames * snow.swayFreq + snow.phase) * snow.swayAmp * 18f * u
    val radius = snow.radius * u
    when (snow.kind) {
        WinterSnowKind.DUST -> drawCircle(
            color = Color(0xFFE8F4FF).copy(alpha = alpha),
            radius = radius,
            center = Offset(x, y),
        )
        WinterSnowKind.BOKEH -> drawCircle(
            brush = Brush.radialGradient(
                0f to Color.White.copy(alpha = 0.9f * alpha),
                0.55f to Color(0xFFD2ECFF).copy(alpha = 0.42f * alpha),
                1f to Color.Transparent,
                center = Offset(x, y),
                radius = radius,
            ),
            radius = radius,
            center = Offset(x, y),
        )
        WinterSnowKind.CRYSTAL -> rotate(
            degrees = snow.rot + snow.rotSpeed * frames,
            pivot = Offset(x, y),
        ) {
            translate(left = x, top = y) {
                val stroke = Stroke(
                    width = max(1.1f * u, radius * 0.13f),
                    cap = StrokeCap.Round,
                )
                repeat(6) { i ->
                    rotate(degrees = i * 60f, pivot = Offset.Zero) {
                        val b1 = radius * 0.58f
                        val len = radius * 0.34f
                        drawPath(
                            Path().apply {
                                moveTo(0f, 0f)
                                lineTo(0f, -radius)
                                moveTo(0f, -b1)
                                lineTo(-len * 0.75f, -b1 - len * 0.55f)
                                moveTo(0f, -b1)
                                lineTo(len * 0.75f, -b1 - len * 0.55f)
                            },
                            color = Color(0xFFEAF6FF).copy(alpha = alpha),
                            style = stroke,
                        )
                    }
                }
            }
        }
    }
}
