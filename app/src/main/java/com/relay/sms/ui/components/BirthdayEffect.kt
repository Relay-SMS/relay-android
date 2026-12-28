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
import androidx.compose.ui.graphics.StrokeCap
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
 * Kristin 2026-12-28 — happy birthday screen effect in the conversation
 * when a message is sent or received containing one of the four trigger
 * keywords from the effect she supplied ("Happy Birthday", "HBD",
 * "Birthday", "Bday"), ported from that canvas effect to native Compose
 * drawing: glossy helium balloons rising, tumbling confetti, golden
 * sparkles, and a soft celebratory glow.
 *
 * Same rules as the fireworks effect: purely decorative, never intercepts
 * touches, carries no semantics, respects the system reduce-motion
 * switch, and plays only for a message that arrives while the thread is
 * open — opening a thread whose last message matches does not replay it.
 */
private val BIRTHDAY_TRIGGERS = listOf(
    "happy birthday",
    "hbd",
    "birthday",
    "bday",
)

/** True when [body] contains a birthday trigger as whole words. */
fun birthdayTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return BIRTHDAY_TRIGGERS.any { padded.contains(" $it ") }
}

private class BalloonColors(val main: Color, val light: Color, val dark: Color)

private val BALLOON_COLORS = listOf(
    BalloonColors(Color(0xFFFF4D8D), Color(0xFFFF9EC2), Color(0xFFB81D58)),
    BalloonColors(Color(0xFF4CC9F0), Color(0xFFA5E8FF), Color(0xFF1D84B5)),
    BalloonColors(Color(0xFFFFD166), Color(0xFFFFF0B8), Color(0xFFC98A00)),
    BalloonColors(Color(0xFFA855F7), Color(0xFFD8B4FE), Color(0xFF6B21A8)),
    BalloonColors(Color(0xFF34D399), Color(0xFFA7F3D0), Color(0xFF047857)),
    BalloonColors(Color(0xFFFF7849), Color(0xFFFFC1A6), Color(0xFFC2410C)),
)

private val CONFETTI_COLORS = listOf(
    Color(0xFFFFD166),
    Color(0xFFFF4D8D),
    Color(0xFF4CC9F0),
    Color(0xFFA855F7),
    Color(0xFF34D399),
    Color.White,
    Color(0xFFFF7849),
)

private const val BALLOON_COUNT = 16
private const val CONFETTI_COUNT = 120
private const val SPARKLE_COUNT = 24
private const val EFFECT_MS = 5_200L
private const val FADE_MS = 1_200L

private class Balloon(
    val baseX: Float,
    val startY: Float,
    val radiusX: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val stringLen: Float,
    val colors: BalloonColors,
)

private enum class ConfettiShape { RIBBON, CIRCLE, CURL }

private class Confetti(
    val startX: Float,
    val startY: Float,
    val color: Color,
    val shape: ConfettiShape,
    val width: Float,
    val height: Float,
    val vx: Float,
    val vy: Float,
    val rotZ: Float,
    val rotSpeed: Float,
    val flip: Float,
    val flipSpeed: Float,
    val swayPhase: Float,
)

private class Sparkle(
    val x: Float,
    val y: Float,
    val size: Float,
    val phase: Float,
    val speed: Float,
)

private class BirthdayScene(
    val balloons: List<Balloon>,
    val confetti: List<Confetti>,
    val sparkles: List<Sparkle>,
)

private fun makeScene(seed: Long): BirthdayScene {
    val random = Random(seed)
    val balloons = List(BALLOON_COUNT) { index ->
        val spread = 1f / (BALLOON_COUNT + 1)
        Balloon(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 0.9f,
            startY = 1.08f + random.nextFloat() * 0.35f,
            radiusX = 24f + random.nextFloat() * 14f,
            risePerFrame = 1.65f + random.nextFloat() * 1.35f,
            swayAmp = 18f + random.nextFloat() * 28f,
            swayFreq = 0.014f + random.nextFloat() * 0.012f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            stringLen = 68f + random.nextFloat() * 38f,
            colors = BALLOON_COLORS[random.nextInt(BALLOON_COLORS.size)],
        )
    }
    val confetti = List(CONFETTI_COUNT) {
        val shape = when {
            random.nextFloat() < 0.55f -> ConfettiShape.RIBBON
            random.nextFloat() < 0.72f -> ConfettiShape.CIRCLE
            else -> ConfettiShape.CURL
        }
        val width = 8f + random.nextFloat() * 8f
        Confetti(
            startX = random.nextFloat(),
            startY = -0.03f - random.nextFloat() * 0.65f,
            color = CONFETTI_COLORS[random.nextInt(CONFETTI_COLORS.size)],
            shape = shape,
            width = width,
            height = if (shape == ConfettiShape.RIBBON) 4f + random.nextFloat() * 4f else width,
            vx = (random.nextFloat() - 0.5f) * 2.2f,
            vy = 2.0f + random.nextFloat() * 2.6f,
            rotZ = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.14f,
            flip = random.nextFloat() * (2 * PI).toFloat(),
            flipSpeed = 0.06f + random.nextFloat() * 0.12f,
            swayPhase = random.nextFloat() * (2 * PI).toFloat(),
        )
    }
    val sparkles = List(SPARKLE_COUNT) {
        Sparkle(
            x = 0.1f + random.nextFloat() * 0.8f,
            y = 0.1f + random.nextFloat() * 0.72f,
            size = 4f + random.nextFloat() * 9f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            speed = 0.04f + random.nextFloat() * 0.05f,
        )
    }
    return BirthdayScene(balloons, confetti, sparkles)
}

/**
 * Full-screen birthday balloons/confetti for the newest message in a
 * thread. [messageKey] identifies the newest message (conversation + id);
 * [body] is its text. The first message seen after entering the thread
 * never plays.
 */
@Composable
fun BirthdayOverlay(messageKey: String?, body: String?) {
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
                if (!reduceMotion && body != null && birthdayTrigger(body)) {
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
        val fadeStart = EFFECT_MS - FADE_MS
        val globalAlpha = if (elapsedMs > fadeStart) {
            1f - (elapsedMs - fadeStart).toFloat() / FADE_MS
        } else {
            1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawGlow(frames, globalAlpha)
        scene.sparkles.forEach { drawSparkle(it, frames, globalAlpha, unit) }
        scene.balloons.forEach { drawBalloon(it, frames, globalAlpha, unit) }
        scene.confetti.forEach { drawConfetti(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawGlow(frames: Float, globalAlpha: Float) {
    // Soft radial burst behind the balloons, expanding and fading out.
    val alpha = (0.32f - 0.008f * frames).coerceAtLeast(0f)
    if (alpha <= 0.005f) return
    val maxRadius = size.maxDimension * 0.42f
    val radius = maxRadius - (maxRadius - 20f) * Math.pow(0.92, frames.toDouble()).toFloat()
    val center = Offset(size.width * 0.5f, size.height * 0.52f)
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Color(0xFFFFD166).copy(alpha = 0.55f),
                Color(0xFFFF4D8D).copy(alpha = 0.25f),
                Color.Transparent,
            ),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
        alpha = alpha * globalAlpha,
    )
}

private fun DrawScope.drawSparkle(sparkle: Sparkle, frames: Float, globalAlpha: Float, unit: Float) {
    val pulse = sin(frames * sparkle.speed + sparkle.phase).coerceAtLeast(0f)
    if (pulse <= 0.05f) return
    val s = sparkle.size * pulse * unit
    val center = Offset(sparkle.x * size.width, sparkle.y * size.height)
    val path = Path().apply {
        moveTo(center.x, center.y - s)
        quadraticBezierTo(center.x, center.y, center.x + s, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y + s)
        quadraticBezierTo(center.x, center.y, center.x - s, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y - s)
        close()
    }
    drawPath(path, Color(0xFFFFE89A), alpha = globalAlpha * pulse * 0.9f)
}

private fun DrawScope.drawBalloon(balloon: Balloon, frames: Float, globalAlpha: Float, unit: Float) {
    val radiusX = balloon.radiusX * unit
    val radiusY = radiusX * 1.24f
    val centerY = balloon.startY * size.height - balloon.risePerFrame * unit * frames
    if (centerY + radiusY + balloon.stringLen * unit < 0f) return
    val sway = sin(frames * balloon.swayFreq + balloon.phase) * balloon.swayAmp * unit
    val centerX = balloon.baseX * size.width + sway
    val tiltDegrees = cos(frames * balloon.swayFreq + balloon.phase) * 0.14f * 180f / PI.toFloat()

    translate(centerX, centerY) {
        rotate(tiltDegrees, pivot = Offset.Zero) {
            drawBalloonString(balloon, frames, radiusY, unit, globalAlpha)
            // Knotted base triangle.
            val knot = Path().apply {
                moveTo(-4f * unit, radiusY + 6f * unit)
                lineTo(4f * unit, radiusY + 6f * unit)
                lineTo(0f, radiusY - 1f * unit)
                close()
            }
            drawPath(knot, balloon.colors.dark, alpha = globalAlpha)
            // Glossy radial-gradient body.
            drawOval(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to balloon.colors.light,
                        0.45f to balloon.colors.main,
                        1f to balloon.colors.dark,
                    ),
                    center = Offset(-radiusX * 0.35f, -radiusY * 0.35f),
                    radius = radiusY * 1.1f,
                ),
                topLeft = Offset(-radiusX, -radiusY),
                size = Size(radiusX * 2f, radiusY * 2f),
                alpha = globalAlpha,
            )
            // Crisp curved specular highlight.
            rotate(-0.45f * 180f / PI.toFloat(), pivot = Offset(-radiusX * 0.38f, -radiusY * 0.36f)) {
                drawOval(
                    color = Color.White.copy(alpha = 0.42f),
                    topLeft = Offset(-radiusX * 0.6f, -radiusY * 0.68f),
                    size = Size(radiusX * 0.44f, radiusY * 0.64f),
                    alpha = globalAlpha,
                )
            }
        }
    }
}

private fun DrawScope.drawBalloonString(
    balloon: Balloon,
    frames: Float,
    radiusY: Float,
    unit: Float,
    globalAlpha: Float,
) {
    val stringLen = balloon.stringLen * unit
    val wave1 = sin(frames * 0.08f + balloon.phase) * 9f * unit
    val wave2 = cos(frames * 0.07f + balloon.phase) * 11f * unit
    val path = Path().apply {
        moveTo(0f, radiusY + 5f * unit)
        cubicTo(
            wave1,
            radiusY + stringLen * 0.35f,
            -wave2,
            radiusY + stringLen * 0.7f,
            wave1 * 0.4f,
            radiusY + stringLen,
        )
    }
    drawPath(
        path,
        Color.White.copy(alpha = 0.42f),
        alpha = globalAlpha,
        style = Stroke(width = 1.5f * unit, cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawConfetti(piece: Confetti, frames: Float, globalAlpha: Float, unit: Float) {
    val y = piece.startY * size.height + piece.vy * unit * frames
    if (y > size.height + 30f * unit) return
    val sway = sin(frames * 0.045f + piece.swayPhase) * 0.9f * unit * frames
    val x = piece.startX * size.width + piece.vx * unit * frames + sway
    val flipScale = cos(piece.flip + piece.flipSpeed * frames)
    val scaleY = if (abs(flipScale) < 0.15f) 0.15f else flipScale
    val width = piece.width * unit
    val height = piece.height * unit
    val alpha = globalAlpha * 0.95f

    translate(x, y) {
        rotate((piece.rotZ + piece.rotSpeed * frames) * 180f / PI.toFloat(), pivot = Offset.Zero) {
            scale(scaleX = 1f, scaleY = scaleY, pivot = Offset.Zero) {
                when (piece.shape) {
                    ConfettiShape.RIBBON -> drawRect(
                        color = piece.color,
                        topLeft = Offset(-width / 2f, -height / 2f),
                        size = Size(width, height),
                        alpha = alpha,
                    )
                    ConfettiShape.CIRCLE -> drawCircle(
                        color = piece.color,
                        radius = width * 0.36f,
                        alpha = alpha,
                    )
                    ConfettiShape.CURL -> drawArc(
                        color = piece.color,
                        startAngle = 0f,
                        sweepAngle = 207f,
                        useCenter = false,
                        topLeft = Offset(-width * 0.55f, -width * 0.55f),
                        size = Size(width * 1.1f, width * 1.1f),
                        alpha = alpha,
                        style = Stroke(width = 2.2f * unit, cap = StrokeCap.Round),
                    )
                }
            }
        }
    }
}
