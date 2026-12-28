/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Valentine's Day / love screen effect in the
 * conversation when a message is sent or received containing one of the
 * trigger keywords/phrases from the effect she supplied ("Happy
 * Valentine's Day", "I love you", "love you", "Be my valentine",
 * "XOXO", "valentine", "heart", "hearts", "love"), ported from that
 * canvas effect to native Compose drawing: glossy crimson/rose/blush
 * hearts (some gold-rimmed) floating up, mini twinkling hearts,
 * fluttering rose petals, shimmering sparkles, and a soft romantic glow.
 *
 * Same rules as the fireworks/birthday effects: purely decorative,
 * never intercepts touches, carries no semantics, respects the system
 * reduce-motion switch, and plays only for a message that arrives while
 * the thread is open — opening a thread whose last message matches does
 * not replay it.
 */
private val VALENTINE_TRIGGERS = listOf(
    "happy valentine s day",
    "happy valentines day",
    "i love you",
    "love you",
    "be my valentine",
    "xoxo",
    "valentine",
    "valentines",
    "heart",
    "hearts",
    "love",
)

/** True when [body] contains a Valentine trigger as whole words. */
fun valentineTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return VALENTINE_TRIGGERS.any { padded.contains(" $it ") }
}

private class HeartColors(val main: Color, val light: Color, val dark: Color, val goldRim: Boolean)

private val HEART_COLORS = listOf(
    HeartColors(Color(0xFFE63946), Color(0xFFFF8A94), Color(0xFF9B1D29), goldRim = false),
    HeartColors(Color(0xFFFF4D6D), Color(0xFFFFA3B5), Color(0xFFC9184A), goldRim = false),
    HeartColors(Color(0xFFFF8FA3), Color(0xFFFFD1DA), Color(0xFFD64567), goldRim = false),
    HeartColors(Color(0xFFFFB3C1), Color(0xFFFFE5EC), Color(0xFFE07A91), goldRim = false),
    HeartColors(Color(0xFFE63946), Color(0xFFFF9EA7), Color(0xFFA41623), goldRim = true),
)

private val PETAL_COLORS = listOf(
    Color(0xFFE63946),
    Color(0xFFFF4D6D),
    Color(0xFFFF758F),
    Color(0xFFFFB3C1),
    Color(0xFFC9184A),
)

private val SPARKLE_COLORS = listOf(
    Color(0xFFFFE58F),
    Color(0xFFFFD166),
    Color(0xFFFFC2D1),
    Color.White,
)

private const val HEART_COUNT = 24
private const val MINI_HEART_COUNT = 18
private const val PETAL_COUNT = 28
private const val SPARKLE_COUNT = 24
private const val EFFECT_MS = 5_600L
private const val FADE_IN_MS = 500L
private const val FADE_OUT_MS = 1_300L

private class GlossyHeart(
    val baseX: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val pulseFreq: Float,
    val colors: HeartColors,
)

private class MiniHeart(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val vx: Float,
    val risePerFrame: Float,
    val color: Color,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class RosePetal(
    val startX: Float,
    val startY: Float,
    val width: Float,
    val height: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val phase: Float,
    val rotZ: Float,
    val rotSpeed: Float,
    val flip: Float,
    val flipSpeed: Float,
    val color: Color,
)

private class ValentineSparkle(
    val x: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val color: Color,
    val phase: Float,
    val speed: Float,
)

private class ValentineScene(
    val hearts: List<GlossyHeart>,
    val miniHearts: List<MiniHeart>,
    val petals: List<RosePetal>,
    val sparkles: List<ValentineSparkle>,
)

private fun makeScene(seed: Long): ValentineScene {
    val random = Random(seed)
    val hearts = List(HEART_COUNT) { index ->
        val spread = 1f / (HEART_COUNT + 1)
        GlossyHeart(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 1.2f,
            startY = 1.05f + random.nextFloat() * 0.35f,
            size = 18f + random.nextFloat() * 20f,
            risePerFrame = 1.25f + random.nextFloat() * 1.3f,
            swayAmp = 18f + random.nextFloat() * 28f,
            swayFreq = 0.015f + random.nextFloat() * 0.014f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            pulseFreq = 0.04f + random.nextFloat() * 0.03f,
            colors = if (random.nextFloat() < 0.2f) {
                HEART_COLORS[4]
            } else {
                HEART_COLORS[random.nextInt(4)]
            },
        )
    }
    val miniHearts = List(MINI_HEART_COUNT) {
        MiniHeart(
            startX = 0.06f + random.nextFloat() * 0.88f,
            startY = 0.35f + random.nextFloat() * 0.7f,
            size = 6f + random.nextFloat() * 7f,
            vx = (random.nextFloat() - 0.5f) * 1.2f,
            risePerFrame = 1.4f + random.nextFloat() * 1.8f,
            color = PETAL_COLORS[random.nextInt(PETAL_COLORS.size)],
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.06f + random.nextFloat() * 0.07f,
        )
    }
    val petals = List(PETAL_COUNT) {
        RosePetal(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            width = 8f + random.nextFloat() * 7f,
            height = 12f + random.nextFloat() * 8f,
            risePerFrame = 0.8f + random.nextFloat() * 1.3f,
            swayAmp = 0.8f + random.nextFloat() * 1.4f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rotZ = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.06f,
            flip = random.nextFloat() * (2 * PI).toFloat(),
            flipSpeed = 0.04f + random.nextFloat() * 0.06f,
            color = PETAL_COLORS[random.nextInt(PETAL_COLORS.size)],
        )
    }
    val sparkles = List(SPARKLE_COUNT) {
        ValentineSparkle(
            x = 0.06f + random.nextFloat() * 0.88f,
            startY = random.nextFloat(),
            size = 4f + random.nextFloat() * 7f,
            risePerFrame = 0.4f + random.nextFloat() * 0.7f,
            color = SPARKLE_COLORS[random.nextInt(SPARKLE_COLORS.size)],
            phase = random.nextFloat() * (2 * PI).toFloat(),
            speed = 0.045f + random.nextFloat() * 0.055f,
        )
    }
    return ValentineScene(hearts, miniHearts, petals, sparkles)
}

/**
 * Full-screen Valentine hearts/petals for the newest message in a
 * thread. [messageKey] identifies the newest message (conversation + id);
 * [body] is its text. The first message seen after entering the thread
 * never plays.
 */
@Composable
fun ValentineOverlay(messageKey: String?, body: String?) {
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
    var seenKey by remember { mutableStateOf<String?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(EFFECT_MS) }

    LaunchedEffect(messageKey, body) {
        when {
            !initialized -> {
                initialized = true
                seenKey = messageKey
            }
            messageKey != null && messageKey != seenKey -> {
                seenKey = messageKey
                if (!reduceMotion && body != null && valentineTrigger(body)) {
                    playSeed = messageKey.hashCode().toLong()
                    elapsedMs = 0L
                }
            }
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

    val scene = remember(playSeed) { makeScene(playSeed) }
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

        drawGlow(frames, globalAlpha)
        scene.sparkles.forEach { drawSparkle(it, frames, globalAlpha, unit) }
        scene.petals.forEach { drawPetal(it, frames, globalAlpha, unit) }
        scene.miniHearts.forEach { drawMiniHeart(it, frames, globalAlpha, unit) }
        scene.hearts.forEach { drawHeart(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawGlow(frames: Float, globalAlpha: Float) {
    // Soft radial romantic glow behind the main wave, expanding/fading.
    val alpha = (0.34f - 0.006f * frames).coerceAtLeast(0f)
    if (alpha <= 0.005f) return
    val maxRadius = size.maxDimension * 0.46f
    val radius = maxRadius - (maxRadius - 30f) * Math.pow(0.93, frames.toDouble()).toFloat()
    val center = Offset(size.width * 0.5f, size.height * 0.58f)
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFFF4D6D).copy(alpha = 0.45f),
                0.5f to Color(0xFFE63946).copy(alpha = 0.2f),
                1f to Color.Transparent,
            ),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
        alpha = alpha * globalAlpha,
    )
}

/** Symmetrical heart path centered near the origin, from the HTML. */
private fun heartPath(size: Float): Path = Path().apply {
    val topCurveHeight = size * 0.3f
    moveTo(0f, topCurveHeight)
    cubicTo(
        -size * 0.05f,
        -size * 0.25f,
        -size * 0.95f,
        -size * 0.2f,
        -size * 0.9f,
        size * 0.32f,
    )
    cubicTo(
        -size * 0.85f,
        size * 0.72f,
        -size * 0.35f,
        size * 0.92f,
        0f,
        size * 1.12f,
    )
    cubicTo(
        size * 0.35f,
        size * 0.92f,
        size * 0.85f,
        size * 0.72f,
        size * 0.9f,
        size * 0.32f,
    )
    cubicTo(
        size * 0.95f,
        -size * 0.2f,
        size * 0.05f,
        -size * 0.25f,
        0f,
        topCurveHeight,
    )
    close()
}

private fun DrawScope.drawHeart(heart: GlossyHeart, frames: Float, globalAlpha: Float, unit: Float) {
    val heartSize = heart.size * unit
    val centerY = heart.startY * size.height - heart.risePerFrame * unit * frames
    if (centerY < -90f * unit || centerY > size.height + 120f * unit) return
    val sway = sin(frames * heart.swayFreq + heart.phase) * heart.swayAmp * unit
    val centerX = heart.baseX * size.width + sway
    val tiltDegrees = cos(frames * heart.swayFreq + heart.phase) * 0.16f * 180f / PI.toFloat()
    val pulse = 1f + sin(frames * heart.pulseFreq + heart.phase) * 0.065f

    translate(centerX, centerY - heartSize * 0.5f) {
        rotate(tiltDegrees, pivot = Offset.Zero) {
            scale(scaleX = pulse, scaleY = pulse, pivot = Offset.Zero) {
                val path = heartPath(heartSize)
                drawPath(
                    path = path,
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0f to heart.colors.light,
                            0.42f to heart.colors.main,
                            1f to heart.colors.dark,
                        ),
                        center = Offset(-heartSize * 0.3f, -heartSize * 0.02f),
                        radius = heartSize * 1.15f,
                    ),
                    alpha = globalAlpha * 0.96f,
                )
                if (heart.colors.goldRim) {
                    drawPath(
                        path = path,
                        color = Color(0xFFFFE58F).copy(alpha = 0.88f),
                        alpha = globalAlpha,
                        style = Stroke(width = 2f * unit),
                    )
                }
                // Specular highlight on the upper-left lobe.
                rotate(-0.55f * 180f / PI.toFloat(), pivot = Offset(-heartSize * 0.36f, heartSize * 0.18f)) {
                    drawOval(
                        color = Color.White.copy(alpha = 0.42f),
                        topLeft = Offset(-heartSize * 0.5f, -heartSize * 0.04f),
                        size = Size(heartSize * 0.28f, heartSize * 0.44f),
                        alpha = globalAlpha,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawMiniHeart(
    mini: MiniHeart,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val twinkle = 0.45f + 0.55f * sin(frames * mini.twinkleSpeed + mini.phase)
    val alpha = globalAlpha * twinkle * 0.9f
    if (alpha <= 0.02f) return
    val y = mini.startY * size.height - mini.risePerFrame * unit * frames
    val x = mini.startX * size.width +
        (mini.vx * frames + sin(frames * 0.03f + mini.phase) * 0.5f * frames) * unit
    translate(x, y) {
        drawPath(heartPath(mini.size * unit), mini.color, alpha = alpha)
    }
}

private fun DrawScope.drawPetal(petal: RosePetal, frames: Float, globalAlpha: Float, unit: Float) {
    val y = petal.startY * size.height - petal.risePerFrame * unit * frames
    if (y < -40f * unit || y > size.height + 40f * unit) return
    val x = petal.startX * size.width +
        sin(frames * 0.022f + petal.phase) * petal.swayAmp * unit * frames
    val flipScale = cos(petal.flip + petal.flipSpeed * frames)
    val scaleY = if (abs(flipScale) < 0.18f) 0.18f else flipScale
    val width = petal.width * unit
    val height = petal.height * unit

    translate(x, y) {
        rotate((petal.rotZ + petal.rotSpeed * frames) * 180f / PI.toFloat(), pivot = Offset.Zero) {
            scale(scaleX = 1f, scaleY = scaleY, pivot = Offset.Zero) {
                val path = Path().apply {
                    moveTo(0f, -height * 0.5f)
                    cubicTo(width * 0.85f, -height * 0.3f, width * 0.75f, height * 0.45f, 0f, height * 0.5f)
                    cubicTo(-width * 0.75f, height * 0.45f, -width * 0.85f, -height * 0.3f, 0f, -height * 0.5f)
                    close()
                }
                drawPath(path, petal.color, alpha = globalAlpha * 0.88f)
            }
        }
    }
}

private fun DrawScope.drawSparkle(
    sparkle: ValentineSparkle,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val pulse = sin(frames * sparkle.speed + sparkle.phase).coerceAtLeast(0f)
    if (pulse <= 0.05f) return
    val s = sparkle.size * pulse * unit
    val center = Offset(
        sparkle.x * size.width,
        sparkle.startY * size.height - sparkle.risePerFrame * unit * frames,
    )
    val path = Path().apply {
        moveTo(center.x, center.y - s)
        quadraticBezierTo(center.x, center.y, center.x + s, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y + s)
        quadraticBezierTo(center.x, center.y, center.x - s, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y - s)
        close()
    }
    drawPath(path, sparkle.color, alpha = globalAlpha * pulse * 0.92f)
}
