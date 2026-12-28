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
import androidx.compose.ui.geometry.Size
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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Summer/Beach screen effect, ported from the
 * canvas effect she supplied to native Compose drawing: a warm
 * golden glow in the top-right sky, twinkling sun sparkles, rising
 * beach balls, starfish and sunglasses, three layered ocean waves
 * with seafoam crests along the bottom, a sandy shoreline on the
 * left with a striped umbrella and lounge chair, and sea spray.
 * Triggers are every keyword/phrase in her file ("Happy Summer",
 * "Summer Vacation", "Going to the beach", "Beach Day", "Beach
 * Trip", "Pool Party", "beach", "summer", "ocean").
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays for a message sent or received while the thread is open,
 * and once on opening for an unread match — never a replay.
 */
private val SUMMER_TRIGGERS = listOf(
    "happy summer",
    "summer vacation",
    "going to the beach",
    "beach day",
    "beach trip",
    "pool party",
    "beach",
    "summer",
    "ocean",
)

/** True when [body] contains a Summer/Beach trigger as whole words. */
fun summerTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return SUMMER_TRIGGERS.any { padded.contains(" $it ") }
}

private const val PROP_COUNT = 10
private const val SPRAY_COUNT = 28
private const val SPARKLE_COUNT = 18
private const val SUMMER_EFFECT_MS = 6_200L
private const val SUMMER_FADE_IN_MS = 650L
private const val SUMMER_FADE_OUT_MS = 1_300L

private enum class BeachPropKind { BALL, STARFISH, SUNGLASSES }

private class BeachProp(
    val baseX: Float,
    val startBelow: Float,
    val kind: BeachPropKind,
    val size: Float,
    val vy: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
)

private class SprayDrop(
    val x: Float,
    val startAboveBottom: Float,
    val radius: Float,
    val vy: Float,
    val phase: Float,
)

private class SunSparkle(
    val x: Float,
    val y: Float,
    val size: Float,
    val phase: Float,
    val speed: Float,
)

private class SummerScene(
    val props: List<BeachProp>,
    val spray: List<SprayDrop>,
    val sparkles: List<SunSparkle>,
)

private fun makeSummerScene(seed: Long): SummerScene {
    val random = Random(seed)
    val kinds = listOf(
        BeachPropKind.BALL,
        BeachPropKind.BALL,
        BeachPropKind.STARFISH,
        BeachPropKind.SUNGLASSES,
    )
    val props = List(PROP_COUNT) { index ->
        val kind = kinds[index % kinds.size]
        BeachProp(
            baseX = (index + 1f) / (PROP_COUNT + 1f) +
                (random.nextFloat() - 0.5f) * 0.08f,
            startBelow = 30f + random.nextFloat() * 200f,
            kind = kind,
            size = if (kind == BeachPropKind.BALL) {
                18f + random.nextFloat() * 12f
            } else {
                16f + random.nextFloat() * 10f
            },
            vy = 0.85f + random.nextFloat() * 0.9f,
            swayAmp = 14f + random.nextFloat() * 22f,
            swayFreq = 0.016f + random.nextFloat() * 0.012f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = random.nextFloat() * 360f,
            rotSpeed = (random.nextFloat() - 0.5f) *
                if (kind == BeachPropKind.BALL) 2.6f else 1.0f,
        )
    }
    val spray = List(SPRAY_COUNT) {
        SprayDrop(
            x = random.nextFloat(),
            startAboveBottom = random.nextFloat() * 140f,
            radius = 2f + random.nextFloat() * 4f,
            vy = 0.65f + random.nextFloat() * 1.1f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
        )
    }
    val sparkles = List(SPARKLE_COUNT) {
        SunSparkle(
            x = random.nextFloat(),
            y = random.nextFloat() * 0.75f,
            size = 2.5f + random.nextFloat() * 4f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            speed = 0.035f + random.nextFloat() * 0.04f,
        )
    }
    return SummerScene(props, spray, sparkles)
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides when it
 * plays; each new non-zero [playToken] plays it once and seeds the
 * scene.
 */
@Composable
fun SummerBeachOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(SUMMER_EFFECT_MS) }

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
            if (elapsedMs >= SUMMER_EFFECT_MS) break
        }
    }
    if (elapsedMs >= SUMMER_EFFECT_MS) return

    val scene = remember(playSeed) { makeSummerScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val masterAlpha = when {
            elapsedMs < SUMMER_FADE_IN_MS ->
                elapsedMs.toFloat() / SUMMER_FADE_IN_MS
            elapsedMs > SUMMER_EFFECT_MS - SUMMER_FADE_OUT_MS ->
                1f - (elapsedMs - (SUMMER_EFFECT_MS - SUMMER_FADE_OUT_MS))
                    .toFloat() / SUMMER_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val u = size.minDimension / 390f

        drawSummerGlow(masterAlpha)
        scene.sparkles.forEach { drawSunSparkle(it, frames, masterAlpha, u) }
        scene.props.forEach { drawBeachProp(it, frames, masterAlpha, u) }
        drawOceanWaves(frames, masterAlpha, u)
        scene.spray.forEach { drawSprayDrop(it, frames, masterAlpha, u) }
    }
}

private fun DrawScope.drawSummerGlow(masterAlpha: Float) {
    val center = Offset(size.width * 0.78f, size.height * 0.18f)
    val radius = max(size.width, size.height) * 0.48f
    drawRect(
        brush = Brush.radialGradient(
            0f to Color(0xFFFDE047).copy(alpha = 0.36f * 0.55f * masterAlpha),
            0.45f to Color(0xFFFB923C).copy(alpha = 0.16f * 0.55f * masterAlpha),
            1f to Color.Transparent,
            center = center,
            radius = radius,
        ),
        size = size,
    )
}

private fun DrawScope.drawSunSparkle(
    sparkle: SunSparkle,
    frames: Float,
    masterAlpha: Float,
    u: Float,
) {
    val pulse = max(0f, sin(frames * sparkle.speed + sparkle.phase))
    if (pulse <= 0.05f) return
    val s = sparkle.size * pulse * 1.6f * u
    val center = Offset(sparkle.x * size.width, sparkle.y * size.height)
    drawPath(
        Path().apply {
            moveTo(center.x, center.y - s)
            quadraticBezierTo(center.x, center.y, center.x + s, center.y)
            quadraticBezierTo(center.x, center.y, center.x, center.y + s)
            quadraticBezierTo(center.x, center.y, center.x - s, center.y)
            quadraticBezierTo(center.x, center.y, center.x, center.y - s)
            close()
        },
        color = Color(0xFFFEF08A).copy(alpha = masterAlpha * pulse * 0.78f),
    )
}

private fun DrawScope.drawBeachProp(
    prop: BeachProp,
    frames: Float,
    masterAlpha: Float,
    u: Float,
) {
    val y = size.height + prop.startBelow * u - prop.vy * u * frames
    if (y < -70f * u || y > size.height + 100f * u) return
    val x = prop.baseX * size.width +
        sin(frames * prop.swayFreq + prop.phase) * prop.swayAmp * u
    val alpha = masterAlpha * 0.95f
    rotate(degrees = prop.rot + prop.rotSpeed * frames, pivot = Offset(x, y)) {
        translate(left = x, top = y) {
            when (prop.kind) {
                BeachPropKind.BALL -> drawBeachBall(prop.size * u, alpha)
                BeachPropKind.STARFISH -> drawStarfish(prop.size * u, alpha)
                BeachPropKind.SUNGLASSES -> drawSunglasses(prop.size * u, alpha)
            }
        }
    }
}

private fun DrawScope.drawBeachBall(r: Float, alpha: Float) {
    val slices = listOf(
        Color(0xFFEF4444),
        Color(0xFFF8FAFC),
        Color(0xFF38BDF8),
        Color(0xFFFACC15),
        Color(0xFFF8FAFC),
        Color(0xFFFB923C),
    )
    slices.forEachIndexed { i, color ->
        drawArc(
            color = color.copy(alpha = alpha),
            startAngle = i * 60f,
            sweepAngle = 60f,
            useCenter = true,
            topLeft = Offset(-r, -r),
            size = Size(r * 2f, r * 2f),
        )
    }
    drawCircle(
        color = Color.White.copy(alpha = 0.45f * alpha),
        radius = r * 0.25f,
        center = Offset(-r * 0.3f, -r * 0.3f),
    )
    drawCircle(
        color = Color.White.copy(alpha = alpha),
        radius = r * 0.2f,
        center = Offset.Zero,
    )
}

private fun DrawScope.drawStarfish(r: Float, alpha: Float) {
    drawPath(
        Path().apply {
            repeat(10) { i ->
                val rad = if (i % 2 == 0) r else r * 0.42f
                val a = (PI / 5.0 * i - PI / 2.0).toFloat()
                val px = cos(a) * rad
                val py = sin(a) * rad
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            close()
        },
        color = Color(0xFFFB7185).copy(alpha = alpha),
    )
    drawCircle(
        color = Color(0xFFFFE4E6).copy(alpha = alpha),
        radius = r * 0.16f,
        center = Offset.Zero,
    )
}

private fun DrawScope.drawSunglasses(r: Float, alpha: Float) {
    val lensSize = Size(r * 0.85f, r * 0.65f)
    val corner = CornerRadius(r * 0.2f, r * 0.2f)
    listOf(-r * 0.95f, r * 0.1f).forEach { left ->
        drawRoundRect(
            color = Color(0xFF0F172A).copy(alpha = alpha),
            topLeft = Offset(left, -r * 0.35f),
            size = lensSize,
            cornerRadius = corner,
        )
        drawRoundRect(
            color = Color(0xFFFACC15).copy(alpha = alpha),
            topLeft = Offset(left, -r * 0.35f),
            size = lensSize,
            cornerRadius = corner,
            style = Stroke(width = max(2f, r * 0.12f)),
        )
    }
    drawLine(
        color = Color(0xFFFACC15).copy(alpha = alpha),
        start = Offset(-r * 0.1f, -r * 0.15f),
        end = Offset(r * 0.1f, -r * 0.15f),
        strokeWidth = max(2f, r * 0.12f),
    )
}

private data class WaveLayer(
    val amp: Float,
    val freq: Float,
    val speed: Float,
    val yOffFactor: Float,
    val fill: Color,
    val foam: Color,
)

private fun DrawScope.drawOceanWaves(frames: Float, masterAlpha: Float, u: Float) {
    val baseH = min(size.height * 0.24f, 155f * u)
    val layers = listOf(
        WaveLayer(
            16f,
            0.0085f,
            0.025f,
            1.12f,
            Color(0xFF0EA5E9).copy(alpha = 0.38f),
            Color(0xFFE0F2FE).copy(alpha = 0.35f),
        ),
        WaveLayer(
            20f,
            0.011f,
            -0.032f,
            0.82f,
            Color(0xFF06B6D4).copy(alpha = 0.55f),
            Color(0xFFECFEFF).copy(alpha = 0.52f),
        ),
        WaveLayer(
            14f,
            0.014f,
            0.042f,
            0.52f,
            Color(0xFF0284C7).copy(alpha = 0.72f),
            Color.White.copy(alpha = 0.72f),
        ),
    )
    layers.forEach { layer ->
        val crest = Path()
        var x = 0f
        while (x <= size.width + 10f * u) {
            val y = size.height - baseH * layer.yOffFactor +
                sin(x / u * layer.freq + frames * layer.speed) * layer.amp * u
            if (x == 0f) crest.moveTo(x, y) else crest.lineTo(x, y)
            x += 12f * u
        }
        drawPath(
            Path().apply {
                moveTo(0f, size.height)
                addPath(crest)
                lineTo(size.width, size.height)
                close()
            },
            color = layer.fill.copy(alpha = layer.fill.alpha * masterAlpha),
        )
        drawPath(
            crest,
            color = layer.foam.copy(alpha = layer.foam.alpha * masterAlpha),
            style = Stroke(width = 4f * u, cap = StrokeCap.Round),
        )
    }
    drawSandAndUmbrella(frames, masterAlpha, u)
}

private fun DrawScope.drawSandAndUmbrella(frames: Float, masterAlpha: Float, u: Float) {
    val sandPeakY = size.height - min(size.height * 0.2f, 118f * u)
    val sandEndX = min(size.width * 0.56f, 460f * u)
    val shore = Path().apply {
        moveTo(0f, sandPeakY)
        cubicTo(
            sandEndX * 0.42f,
            sandPeakY - 12f * u,
            sandEndX * 0.68f,
            size.height - 48f * u,
            sandEndX,
            size.height,
        )
    }
    drawPath(
        Path().apply {
            moveTo(0f, size.height)
            lineTo(0f, sandPeakY)
            addPath(shore)
            close()
        },
        brush = Brush.verticalGradient(
            0f to Color(0xFFFDE68A).copy(alpha = masterAlpha),
            0.55f to Color(0xFFF5C96B).copy(alpha = masterAlpha),
            1f to Color(0xFFD9A043).copy(alpha = masterAlpha),
            startY = sandPeakY,
            endY = size.height,
        ),
    )
    drawPath(
        shore,
        color = Color.White.copy(alpha = 0.55f * masterAlpha),
        style = Stroke(width = 3f * u),
    )

    val uX = max(76f * u, sandEndX * 0.32f)
    val uY = sandPeakY + 26f * u
    val sway = sin(frames * 0.025f) * 0.03f
    rotate(degrees = sway * 180f / PI.toFloat(), pivot = Offset(uX, uY)) {
        translate(left = uX, top = uY) {
            drawOval(
                color = Color(0xFF784810).copy(alpha = 0.22f * masterAlpha),
                topLeft = Offset(-36f * u, 26f * u),
                size = Size(84f * u, 20f * u),
            )
            drawLine(
                color = Color(0xFF78350F).copy(alpha = masterAlpha),
                start = Offset(-4f * u, 34f * u),
                end = Offset(14f * u, -42f * u),
                strokeWidth = 4.5f * u,
                cap = StrokeCap.Round,
            )
            drawUmbrellaCanopy(masterAlpha, u)
            drawLoungeChair(masterAlpha, u)
        }
    }
}

private fun DrawScope.drawUmbrellaCanopy(masterAlpha: Float, u: Float) {
    translate(left = 14f * u, top = -42f * u) {
        rotate(degrees = 0.24f * 180f / PI.toFloat(), pivot = Offset.Zero) {
            val rU = 46f * u
            drawArc(
                color = Color(0xFFEF4444).copy(alpha = masterAlpha),
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = true,
                topLeft = Offset(-rU, 8f * u - rU),
                size = Size(rU * 2f, rU * 2f),
            )
            drawPath(
                Path().apply {
                    moveTo(0f, -rU + 8f * u)
                    quadraticBezierTo(-16f * u, -8f * u, -18f * u, 8f * u)
                    lineTo(18f * u, 8f * u)
                    quadraticBezierTo(16f * u, -8f * u, 0f, -rU + 8f * u)
                    close()
                },
                color = Color(0xFFFFFBEB).copy(alpha = masterAlpha),
            )
            drawPath(
                Path().apply {
                    moveTo(0f, -rU + 8f * u)
                    quadraticBezierTo(28f * u, -14f * u, 36f * u, 8f * u)
                    lineTo(18f * u, 8f * u)
                    quadraticBezierTo(16f * u, -8f * u, 0f, -rU + 8f * u)
                    close()
                },
                color = Color(0xFFFACC15).copy(alpha = masterAlpha),
            )
            drawCircle(
                color = Color(0xFF78350F).copy(alpha = masterAlpha),
                radius = 3.5f * u,
                center = Offset(0f, -rU + 6f * u),
            )
        }
    }
}

private fun DrawScope.drawLoungeChair(masterAlpha: Float, u: Float) {
    translate(left = 42f * u, top = 22f * u) {
        val leg = Color(0xFF92400E).copy(alpha = masterAlpha)
        drawLine(leg, Offset(-18f * u, 12f * u), Offset(-10f * u, -2f * u), 3.5f * u, StrokeCap.Round)
        drawLine(leg, Offset(14f * u, 12f * u), Offset(8f * u, 0f), 3.5f * u, StrokeCap.Round)
        val sling = Path().apply {
            moveTo(-22f * u, -16f * u)
            lineTo(-4f * u, 2f * u)
            lineTo(22f * u, -2f * u)
        }
        drawPath(
            sling,
            color = Color(0xFF0EA5E9).copy(alpha = masterAlpha),
            style = Stroke(width = 6.5f * u, cap = StrokeCap.Round),
        )
        drawPath(
            Path().apply {
                moveTo(-20f * u, -14f * u)
                lineTo(-4f * u, 2f * u)
                lineTo(20f * u, -2f * u)
            },
            color = Color(0xFFF0F9FF).copy(alpha = masterAlpha),
            style = Stroke(width = 2f * u, cap = StrokeCap.Round),
        )
    }
}

private fun DrawScope.drawSprayDrop(
    drop: SprayDrop,
    frames: Float,
    masterAlpha: Float,
    u: Float,
) {
    val cycle = size.height * 0.55f
    val risen = (drop.startAboveBottom * u + drop.vy * u * frames) % cycle
    val y = size.height - risen
    val x = drop.x * size.width + sin(frames * 0.03f + drop.phase) * 6f * u
    drawCircle(
        color = Color(0xFFE0F2FE).copy(alpha = masterAlpha * 0.65f),
        radius = drop.radius * u,
        center = Offset(x, y),
    )
}
