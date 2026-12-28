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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Merry Christmas screen effect in the
 * conversation when a message is sent or received containing one of
 * the trigger keywords/phrases from the effect she supplied ("Merry
 * Christmas", "Xmas", "Happy Holidays", "Christmas", "Season's
 * Greetings"; "Happy Christmas" kept too; bare "Snow" moved to the
 * separate Winter effect so snow wording never fires both), ported
 * from that
 * newer canvas effect (effect2) to native Compose drawing: a storybook
 * winter-mountain scene with multi-layered falling snow (dust, bokeh,
 * and detailed 6-point crystals), twinkling golden stars, snow-capped
 * peaks, a cozy glowing log cabin with chimney smoke, side pines, a
 * decorated tree with gifts, twinkling string lights across the top,
 * glossy red/gold baubles swinging from the top corners. No Santa
 * or sleigh, per her file.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays for a message sent or received while the thread is open,
 * and once on opening for an unread match — never a replay.
 */
private val CHRISTMAS_TRIGGERS = listOf(
    "merry christmas",
    "happy christmas",
    "xmas",
    "happy holidays",
    "christmas",
    "season s greetings",
    "seasons greetings",
)

/** True when [body] contains a Christmas trigger as whole words. */
fun christmasTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return CHRISTMAS_TRIGGERS.any { padded.contains(" $it ") }
}

private val STRING_LIGHT_COLORS = listOf(
    Color(0xFFFFD166),
    Color(0xFFFFF3B0),
    Color(0xFF7DD3FC),
    Color(0xFFBAE6FD),
    Color(0xFFFDE68A),
    Color(0xFFF87171),
)

private const val SNOW_COUNT = 110
private const val GOLD_STAR_COUNT = 18
private const val CHRISTMAS_EFFECT_MS = 6_200L
private const val CHRISTMAS_FADE_IN_MS = 700L
private const val CHRISTMAS_FADE_OUT_MS = 1_300L
private const val ORNAMENT_OPACITY = 0.95f

private enum class SnowKind { DUST, BOKEH, CRYSTAL }

private class ChristmasSnow(
    val startX: Float,
    val startY: Float,
    val kind: SnowKind,
    val radius: Float,
    val fallPerFrame: Float,
    val alpha: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
)

private class GoldenStar(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val fallPerFrame: Float,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class ChristmasScene(
    val snow: List<ChristmasSnow>,
    val stars: List<GoldenStar>,
    val lightPhases: List<Float>,
)

private fun makeChristmasScene(seed: Long): ChristmasScene {
    val random = Random(seed)
    val snow = List(SNOW_COUNT) {
        val roll = random.nextFloat()
        val kind = when {
            roll < 0.48f -> SnowKind.DUST
            roll < 0.80f -> SnowKind.BOKEH
            else -> SnowKind.CRYSTAL
        }
        ChristmasSnow(
            startX = random.nextFloat() * 1.15f - 0.075f,
            startY = random.nextFloat(),
            kind = kind,
            radius = when (kind) {
                SnowKind.DUST -> 1.2f + random.nextFloat() * 1.8f
                SnowKind.BOKEH -> 3.5f + random.nextFloat() * 5.2f
                SnowKind.CRYSTAL -> 6.5f + random.nextFloat() * 7.5f
            },
            fallPerFrame = when (kind) {
                SnowKind.DUST -> 0.55f + random.nextFloat() * 0.7f
                SnowKind.BOKEH -> 0.85f + random.nextFloat() * 0.9f
                SnowKind.CRYSTAL -> 1.0f + random.nextFloat() * 1.1f
            },
            alpha = when (kind) {
                SnowKind.DUST -> 0.35f + random.nextFloat() * 0.4f
                SnowKind.BOKEH -> 0.25f + random.nextFloat() * 0.32f
                SnowKind.CRYSTAL -> 0.65f + random.nextFloat() * 0.32f
            },
            swayAmp = 0.45f + random.nextFloat() * 1.1f,
            swayFreq = 0.012f + random.nextFloat() * 0.016f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = random.nextFloat() * 360f,
            rotSpeed = (random.nextFloat() - 0.5f) * 1.43f,
        )
    }
    val stars = List(GOLD_STAR_COUNT) {
        GoldenStar(
            startX = 0.06f + random.nextFloat() * 0.88f,
            startY = random.nextFloat() * 0.85f,
            size = 4f + random.nextFloat() * 7f,
            fallPerFrame = 0.25f + random.nextFloat() * 0.35f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.035f + random.nextFloat() * 0.04f,
        )
    }
    return ChristmasScene(
        snow = snow,
        stars = stars,
        lightPhases = List(24) { random.nextFloat() * (2 * PI).toFloat() },
    )
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides
 * when it plays; each new non-zero [playToken] plays it
 * once and seeds the scene.
 */
@Composable
fun ChristmasOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(CHRISTMAS_EFFECT_MS) }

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
            if (elapsedMs >= CHRISTMAS_EFFECT_MS) break
        }
    }
    if (elapsedMs >= CHRISTMAS_EFFECT_MS) return

    val scene = remember(playSeed) { makeChristmasScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < CHRISTMAS_FADE_IN_MS ->
                elapsedMs.toFloat() / CHRISTMAS_FADE_IN_MS
            elapsedMs > CHRISTMAS_EFFECT_MS - CHRISTMAS_FADE_OUT_MS ->
                1f - (elapsedMs - (CHRISTMAS_EFFECT_MS - CHRISTMAS_FADE_OUT_MS))
                    .toFloat() / CHRISTMAS_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawWinterLandscape(elapsedMs.toFloat(), globalAlpha)
        scene.stars.forEach { drawGoldenStar(it, frames, globalAlpha, unit) }
        scene.snow.forEach { drawChristmasSnow(it, frames, globalAlpha, unit) }
        drawStringLights(scene.lightPhases, frames, globalAlpha, unit)
        drawCornerBaubles(frames, globalAlpha, unit)
    }
}

private fun DrawScope.drawChristmasSnow(
    snow: ChristmasSnow,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (snow.startY * size.height + snow.fallPerFrame * unit * frames)
        .mod(size.height + 48f * unit) - 24f * unit
    val x = snow.startX * size.width +
        sin(frames * snow.swayFreq + snow.phase) * snow.swayAmp * 18f * unit
    val alpha = globalAlpha * snow.alpha
    if (alpha <= 0.01f) return
    val radius = snow.radius * unit
    when (snow.kind) {
        SnowKind.DUST -> drawCircle(
            color = Color(0xFFE8F4FF),
            radius = radius,
            center = Offset(x, y),
            alpha = alpha,
        )
        SnowKind.BOKEH -> drawCircle(
            brush = Brush.radialGradient(
                0f to Color.White.copy(alpha = 0.9f),
                0.55f to Color(0xFFD2ECFF).copy(alpha = 0.4f),
                1f to Color.Transparent,
                center = Offset(x, y),
                radius = radius,
            ),
            radius = radius,
            center = Offset(x, y),
            alpha = alpha,
        )
        SnowKind.CRYSTAL -> translate(x, y) {
            rotate(snow.rot + snow.rotSpeed * frames, pivot = Offset.Zero) {
                repeat(6) { arm ->
                    rotate(arm * 60f, pivot = Offset.Zero) {
                        val branch = radius * 0.58f
                        val len = radius * 0.34f
                        val stroke = (radius * 0.13f).coerceAtLeast(1.1f * unit)
                        drawLine(
                            color = Color(0xFFEAF6FF),
                            start = Offset.Zero,
                            end = Offset(0f, -radius),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                            alpha = alpha,
                        )
                        drawLine(
                            color = Color(0xFFEAF6FF),
                            start = Offset(0f, -branch),
                            end = Offset(-len * 0.75f, -branch - len * 0.55f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                            alpha = alpha,
                        )
                        drawLine(
                            color = Color(0xFFEAF6FF),
                            start = Offset(0f, -branch),
                            end = Offset(len * 0.75f, -branch - len * 0.55f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                            alpha = alpha,
                        )
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawGoldenStar(
    star: GoldenStar,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val pulse = 0.35f + 0.65f * abs(sin(frames * star.twinkleSpeed + star.phase))
    val alpha = globalAlpha * pulse * ORNAMENT_OPACITY
    if (alpha <= 0.02f) return
    val y = (star.startY * size.height + star.fallPerFrame * unit * frames)
        .mod(size.height + 40f * unit) - 20f * unit
    val x = star.startX * size.width +
        sin(frames * 0.015f + star.phase) * 10f * unit
    val s = star.size * (0.75f + 0.35f * pulse) * unit
    drawCircle(
        color = Color(0xFFFBBF24).copy(alpha = 0.3f),
        radius = s * 1.8f,
        center = Offset(x, y),
        alpha = alpha,
    )
    val path = Path().apply {
        moveTo(x, y - s)
        quadraticTo(x, y, x + s, y)
        quadraticTo(x, y, x, y + s)
        quadraticTo(x, y, x - s, y)
        quadraticTo(x, y, x, y - s)
        close()
    }
    drawPath(path, Color(0xFFFFE58F), alpha = alpha)
}

private fun DrawScope.drawStringLights(
    phases: List<Float>,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val colors = STRING_LIGHT_COLORS
    val count = maxOf(10, (size.width / (58f * unit)).toInt())
    val points = (0..count).map { i ->
        val t = i.toFloat() / count
        Offset(
            t * size.width,
            (18f + sin(t * PI.toFloat()) * 34f + sin(t * PI.toFloat() * 2f) * 8f) * unit,
        )
    }
    drawPath(
        Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        },
        color = Color(0xFFCBD5E1).copy(alpha = 0.38f * globalAlpha),
        style = Stroke(width = 1.6f * unit),
    )
    points.forEachIndexed { i, point ->
        val phase = phases[i % phases.size]
        val glow = 0.5f + 0.5f * sin(frames * 0.045f + phase)
        val color = colors[i % colors.size]
        val center = Offset(point.x, point.y + 4f * unit)
        val radius = (4.2f + (i % 3) * 0.9f) * unit
        drawCircle(
            brush = Brush.radialGradient(
                listOf(color.copy(alpha = 0.45f * glow * globalAlpha), Color.Transparent),
                center = center,
                radius = radius * 3.2f,
            ),
            radius = radius * 3.2f,
            center = center,
        )
        drawCircle(
            color.copy(alpha = (0.55f + 0.45f * glow) * globalAlpha),
            radius = radius,
            center = center,
        )
    }
}

private fun DrawScope.drawCornerBaubles(frames: Float, globalAlpha: Float, unit: Float) {
    data class Bauble(
        val x: Float,
        val stringLen: Float,
        val radius: Float,
        val main: Color,
        val light: Color,
        val dark: Color,
        val phase: Float,
        val speed: Float,
    )
    val leftOuterX = maxOf(36f * unit, size.width * 0.07f)
    val leftInnerX = maxOf(76f * unit, size.width * 0.13f)
    val rightInnerX = minOf(size.width - 76f * unit, size.width * 0.87f)
    val rightOuterX = minOf(size.width - 36f * unit, size.width * 0.93f)
    val baubles = listOf(
        Bauble(
            leftOuterX,
            72f,
            16f,
            Color(0xFFE11D48),
            Color(0xFFFDA4AF),
            Color(0xFF881337),
            0.3f,
            0.022f,
        ),
        Bauble(
            leftInnerX,
            108f,
            13f,
            Color(0xFFF59E0B),
            Color(0xFFFEF08A),
            Color(0xFF92400E),
            1.6f,
            0.019f,
        ),
        Bauble(
            rightInnerX,
            104f,
            13f,
            Color(0xFFF59E0B),
            Color(0xFFFEF08A),
            Color(0xFF92400E),
            2.1f,
            0.021f,
        ),
        Bauble(
            rightOuterX,
            68f,
            16f,
            Color(0xFFDC2626),
            Color(0xFFFCA5A5),
            Color(0xFF7F1D1D),
            0.9f,
            0.024f,
        ),
    )
    baubles.forEach { bauble ->
        val angle = sin(frames * bauble.speed + bauble.phase) * 0.08f
        rotate(degrees = angle * 180f / PI.toFloat(), pivot = Offset(bauble.x, 0f)) {
            drawLine(
                color = Color.White.copy(alpha = 0.45f * globalAlpha),
                start = Offset(bauble.x, 0f),
                end = Offset(bauble.x, bauble.stringLen * unit),
                strokeWidth = 1.4f * unit,
            )
            drawRect(
                color = Color(0xFFFCD34D).copy(alpha = globalAlpha),
                topLeft = Offset(bauble.x - 4f * unit, (bauble.stringLen - 2f) * unit),
                size = Size(8f * unit, 6f * unit),
            )
            val center = Offset(bauble.x, (bauble.stringLen + bauble.radius + 2f) * unit)
            drawCircle(
                brush = Brush.radialGradient(
                    0f to bauble.light.copy(alpha = globalAlpha),
                    0.5f to bauble.main.copy(alpha = globalAlpha),
                    1f to bauble.dark.copy(alpha = globalAlpha),
                    center = Offset(center.x - bauble.radius * 0.35f * unit, center.y - bauble.radius * 0.35f * unit),
                    radius = bauble.radius * unit,
                ),
                radius = bauble.radius * unit,
                center = center,
            )
        }
    }
}

private fun DrawScope.drawWinterLandscape(elapsedMs: Float, masterAlpha: Float) {
    val u = size.minDimension / 390f
    val baseY = size.height
    drawRect(
        brush = Brush.radialGradient(
            0f to Color(0xFFBAE6FD).copy(alpha = 0.22f * masterAlpha),
            0.55f to Color(0xFF38BDF8).copy(alpha = 0.08f * masterAlpha),
            1f to Color.Transparent,
            center = Offset(size.width * 0.5f, baseY - 90f * u),
            radius = maxOf(size.width * 0.55f, 280f * u),
        ),
        size = size,
    )
    // Snow-capped far peaks.
    val peaks = listOf(
        Triple(0.16f, 135f, 0.22f),
        Triple(0.52f, 168f, 0.28f),
        Triple(0.84f, 142f, 0.24f),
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
                0f to Color(0xFF94A3B8).copy(alpha = 0.52f * masterAlpha),
                0.5f to Color(0xFF475569).copy(alpha = 0.58f * masterAlpha),
                1f to Color(0xFF1E293B).copy(alpha = 0.72f * masterAlpha),
                startY = peakY,
                endY = baseY,
            ),
        )
        val capH = peakH * u * 0.34f
        val capW = halfW * 0.34f
        drawPath(
            Path().apply {
                moveTo(x, peakY)
                lineTo(x - capW, peakY + capH)
                lineTo(x - capW * 0.35f, peakY + capH * 0.76f)
                lineTo(x + capW * 0.08f, peakY + capH * 1.05f)
                lineTo(x + capW * 0.45f, peakY + capH * 0.78f)
                lineTo(x + capW, peakY + capH)
                close()
            },
            color = Color(0xFFF1F5F9).copy(alpha = 0.62f * masterAlpha),
        )
    }
    // Snowy hill band.
    drawPath(
        Path().apply {
            moveTo(0f, baseY)
            lineTo(0f, baseY - 36f * u)
            quadraticBezierTo(size.width * 0.28f, baseY - 62f * u, size.width * 0.54f, baseY - 34f * u)
            quadraticBezierTo(size.width * 0.8f, baseY - 60f * u, size.width, baseY - 28f * u)
            lineTo(size.width, baseY)
            close()
        },
        brush = Brush.verticalGradient(
            listOf(
                Color(0xFFE2E8F0).copy(alpha = 0.38f * masterAlpha),
                Color(0xFFF8FAFC).copy(alpha = 0.58f * masterAlpha),
            ),
            startY = baseY - 64f * u,
            endY = baseY,
        ),
    )
    // Side pines with snow caps.
    val pines = listOf(
        floatArrayOf(0.07f, 68f, 38f, 18f),
        floatArrayOf(0.12f, 52f, 30f, 14f),
        floatArrayOf(0.91f, 64f, 36f, 16f),
        floatArrayOf(0.95f, 48f, 28f, 12f),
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
                color = Color(0xFF143E36).copy(alpha = 0.85f * masterAlpha),
            )
            drawPath(
                Path().apply {
                    moveTo(x, top)
                    lineTo(x - hw * 0.42f, top + (bot - top) * 0.38f)
                    quadraticBezierTo(x, top + (bot - top) * 0.25f, x + hw * 0.42f, top + (bot - top) * 0.38f)
                    close()
                },
                color = Color(0xFFF1F5F9).copy(alpha = 0.65f * masterAlpha),
            )
        }
    }
    drawCabin(elapsedMs, masterAlpha, u)
    drawDecoratedTree(elapsedMs, masterAlpha, u)
    // Foreground drift.
    drawPath(
        Path().apply {
            moveTo(0f, baseY)
            lineTo(0f, baseY - 10f * u)
            quadraticBezierTo(size.width * 0.35f, baseY - 22f * u, size.width * 0.68f, baseY - 9f * u)
            quadraticBezierTo(size.width * 0.88f, baseY - 18f * u, size.width, baseY - 8f * u)
            lineTo(size.width, baseY)
            close()
        },
        color = Color(0xFFF8FAFC).copy(alpha = 0.52f * masterAlpha),
    )
}

private fun DrawScope.drawCabin(elapsedMs: Float, masterAlpha: Float, u: Float) {
    val cabX = maxOf(95f * u, size.width * 0.26f)
    val cabY = size.height - 24f * u
    val cabW = 64f * u
    val cabH = 42f * u
    repeat(3) { sIdx ->
        val smokeT = (elapsedMs / 4500f + sIdx * 0.35f) % 1f
        val sx = cabX + cabW * 0.26f + sin(elapsedMs / 530f + sIdx * 2f) * 8f * u + smokeT * 18f * u
        val sy = cabY - cabH - 30f * u - smokeT * 38f * u
        drawCircle(
            color = Color(0xFFF1F5F9).copy(alpha = masterAlpha * (1f - smokeT) * 0.45f * 0.32f),
            radius = (5f + smokeT * 8f) * u,
            center = Offset(sx, sy),
        )
    }
    drawRect(
        color = Color(0xFF57534E).copy(alpha = masterAlpha),
        topLeft = Offset(cabX + cabW * 0.18f, cabY - cabH - 24f * u),
        size = Size(12f * u, 22f * u),
    )
    drawRect(
        color = Color(0xFF5C3A21).copy(alpha = masterAlpha),
        topLeft = Offset(cabX - cabW / 2f, cabY - cabH),
        size = Size(cabW, cabH),
    )
    drawPath(
        Path().apply {
            moveTo(cabX - cabW * 0.62f, cabY - cabH + 4f * u)
            lineTo(cabX, cabY - cabH - 28f * u)
            lineTo(cabX + cabW * 0.62f, cabY - cabH + 4f * u)
            close()
        },
        color = Color(0xFF3E2723).copy(alpha = masterAlpha),
    )
    drawPath(
        Path().apply {
            moveTo(cabX - cabW * 0.62f, cabY - cabH + 2f * u)
            lineTo(cabX, cabY - cabH - 29f * u)
            lineTo(cabX + cabW * 0.62f, cabY - cabH + 2f * u)
        },
        color = Color(0xFFF8FAFC).copy(alpha = 0.9f * masterAlpha),
        style = Stroke(width = 4f * u, cap = StrokeCap.Round),
    )
    drawRect(
        color = Color(0xFF3B2314).copy(alpha = masterAlpha),
        topLeft = Offset(cabX - 7f * u, cabY - 22f * u),
        size = Size(14f * u, 22f * u),
    )
    listOf(cabX - 24f * u, cabX + 12f * u).forEach { wx ->
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color(0xFFF59E0B).copy(alpha = 0.35f * masterAlpha), Color.Transparent),
                center = Offset(wx + 6f * u, cabY - 22f * u),
                radius = 18f * u,
            ),
            radius = 18f * u,
            center = Offset(wx + 6f * u, cabY - 22f * u),
        )
        drawRect(
            color = Color(0xFFFDE68A).copy(alpha = masterAlpha),
            topLeft = Offset(wx, cabY - 28f * u),
            size = Size(12f * u, 12f * u),
        )
    }
}

private fun DrawScope.drawDecoratedTree(elapsedMs: Float, masterAlpha: Float, u: Float) {
    val treeX = minOf(size.width - 95f * u, size.width * 0.72f)
    val treeBaseY = size.height - 18f * u
    val treeH = 98f * u
    drawRect(
        color = Color(0xFF4A2C1D).copy(alpha = masterAlpha),
        topLeft = Offset(treeX - 6f * u, treeBaseY - 12f * u),
        size = Size(12f * u, 14f * u),
    )
    repeat(4) { i ->
        val top = treeBaseY - treeH + i * 20f * u
        val bot = top + 34f * u
        val hw = (16f + i * 11f) * u
        drawPath(
            Path().apply {
                moveTo(treeX, top)
                lineTo(treeX - hw, bot)
                lineTo(treeX + hw, bot)
                close()
            },
            color = (if (i % 2 == 0) Color(0xFF14532D) else Color(0xFF166534)).copy(alpha = masterAlpha),
        )
    }
    val bulbs = listOf(
        Triple(-10f, -66f, Color(0xFFF87171)),
        Triple(9f, -62f, Color(0xFFFDE047)),
        Triple(-16f, -46f, Color(0xFF60A5FA)),
        Triple(2f, -48f, Color(0xFFFDE047)),
        Triple(18f, -42f, Color(0xFFF87171)),
        Triple(-22f, -26f, Color(0xFFFDE047)),
        Triple(-4f, -28f, Color(0xFFF87171)),
        Triple(14f, -25f, Color(0xFF60A5FA)),
    )
    bulbs.forEachIndexed { i, (dx, dy, color) ->
        val glow = 0.55f + 0.45f * sin(elapsedMs / 265f + i * 1.4f)
        val center = Offset(treeX + dx * u, treeBaseY + dy * u)
        drawCircle(
            brush = Brush.radialGradient(
                listOf(color.copy(alpha = 0.5f * glow * masterAlpha), Color.Transparent),
                center = center,
                radius = 9f * u,
            ),
            radius = 9f * u,
            center = center,
        )
        drawCircle(color.copy(alpha = glow * masterAlpha), radius = 2.8f * u, center = center)
    }
    // Five-point star topper with glow.
    val starCenter = Offset(treeX, treeBaseY - treeH - 2f * u)
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Color(0xFFF59E0B).copy(alpha = 0.4f * masterAlpha), Color.Transparent),
            center = starCenter,
            radius = 22f * u,
        ),
        radius = 22f * u,
        center = starCenter,
    )
    drawPath(
        Path().apply {
            repeat(10) { i ->
                val r = (if (i % 2 == 0) 10f else 4.5f) * u
                val a = (PI / 5.0 * i - PI / 2.0).toFloat()
                val px = starCenter.x + cos(a) * r
                val py = starCenter.y + sin(a) * r
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            close()
        },
        color = Color(0xFFFDE047).copy(alpha = masterAlpha),
    )
    val gifts = listOf(
        GiftSpec(-26f, 18f, 15f, Color(0xFFDC2626), Color(0xFFFDE047)),
        GiftSpec(10f, 16f, 13f, Color(0xFF2563EB), Color(0xFFE2E8F0)),
        GiftSpec(-4f, 14f, 11f, Color(0xFFD97706), Color(0xFFFEF08A)),
    )
    gifts.forEach { gift ->
        drawRect(
            color = gift.box.copy(alpha = masterAlpha),
            topLeft = Offset(treeX + gift.dx * u, treeBaseY - gift.h * u),
            size = Size(gift.w * u, gift.h * u),
        )
        drawRect(
            color = gift.ribbon.copy(alpha = masterAlpha),
            topLeft = Offset(treeX + (gift.dx + gift.w * 0.42f) * u, treeBaseY - gift.h * u),
            size = Size(gift.w * 0.16f * u, gift.h * u),
        )
        drawRect(
            color = gift.ribbon.copy(alpha = masterAlpha),
            topLeft = Offset(treeX + gift.dx * u, treeBaseY - gift.h * 0.56f * u),
            size = Size(gift.w * u, gift.h * 0.16f * u),
        )
    }
}

private data class GiftSpec(val dx: Float, val w: Float, val h: Float, val box: Color, val ribbon: Color)
