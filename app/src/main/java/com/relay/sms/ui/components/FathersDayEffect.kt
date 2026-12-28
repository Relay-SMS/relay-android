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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Father's Day screen effect in the conversation
 * when a message is sent or received containing one of the trigger
 * keywords/phrases from the effect she supplied ("Happy Father's Day",
 * "Father's Day", "Love you Dad", "Best dad", "Thanks Dad",
 * "Thank you Dad", "dad", "papa"), ported from that canvas effect to
 * native Compose drawing: classic navy and amber glow, rising dad
 * icons (ties, wrenches, trophies), metallic gold/blue stars, rising
 * embers, and golden sparkles.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays only for a message that arrives while the thread is open —
 * opening a thread whose last message matches does not replay it.
 * Note "love you dad" also matches the Valentine effect; both play.
 */
private val FATHERS_DAY_TRIGGERS = listOf(
    "happy father s day",
    "happy fathers day",
    "father s day",
    "fathers day",
    "love you dad",
    "best dad",
    "thanks dad",
    "thank you dad",
    "dad",
    "papa",
)

/** True when [body] contains a Father's Day trigger as whole words. */
fun fathersDayTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return FATHERS_DAY_TRIGGERS.any { padded.contains(" $it ") }
}

private val EMBER_COLORS = listOf(
    Color(0xFFF59E0B),
    Color(0xFFFBBF24),
    Color(0xFF60A5FA),
    Color(0xFF38BDF8),
    Color(0xFF94A3B8),
    Color(0xFFF97316),
)

private const val DAD_ICON_COUNT = 18
private const val METAL_STAR_COUNT = 10
private const val EMBER_COUNT = 36
private const val FATHERS_SPARKLE_COUNT = 20
private const val FATHERS_EFFECT_MS = 6_200L
private const val FATHERS_FADE_IN_MS = 650L
private const val FATHERS_FADE_OUT_MS = 1_300L

private enum class DadIconType { TIE, WRENCH, TROPHY }

private class DadIcon(
    val baseX: Float,
    val startY: Float,
    val type: DadIconType,
    val size: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
)

private class MetalStar(
    val startX: Float,
    val startY: Float,
    val outerR: Float,
    val risePerFrame: Float,
    val rot: Float,
    val rotSpeed: Float,
    val gold: Boolean,
)

private class RisingEmber(
    val startX: Float,
    val startY: Float,
    val radius: Float,
    val risePerFrame: Float,
    val vxPerFrame: Float,
    val phase: Float,
    val color: Color,
)

private class FathersSparkle(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class FathersScene(
    val icons: List<DadIcon>,
    val stars: List<MetalStar>,
    val embers: List<RisingEmber>,
    val sparkles: List<FathersSparkle>,
)

private fun makeFathersScene(seed: Long): FathersScene {
    val random = Random(seed)
    val types = DadIconType.entries
    val icons = List(DAD_ICON_COUNT) { index ->
        val spread = 1f / (DAD_ICON_COUNT + 1)
        DadIcon(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 1.15f,
            startY = 1.04f + random.nextFloat() * 0.34f,
            type = types[index % types.size],
            size = 18f + random.nextFloat() * 13f,
            risePerFrame = 0.85f + random.nextFloat() * 0.95f,
            swayAmp = 10f + random.nextFloat() * 18f,
            swayFreq = 0.014f + random.nextFloat() * 0.011f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = (random.nextFloat() - 0.5f) * 0.35f,
            rotSpeed = (random.nextFloat() - 0.5f) * 0.012f,
        )
    }
    val stars = List(METAL_STAR_COUNT) {
        MetalStar(
            startX = 0.05f + random.nextFloat() * 0.9f,
            startY = random.nextFloat(),
            outerR = 9f + random.nextFloat() * 11f,
            risePerFrame = 0.65f + random.nextFloat() * 0.8f,
            rot = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.025f,
            gold = random.nextFloat() < 0.6f,
        )
    }
    val embers = List(EMBER_COUNT) {
        RisingEmber(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            radius = 2f + random.nextFloat() * 3.5f,
            risePerFrame = 1.0f + random.nextFloat() * 1.4f,
            vxPerFrame = (random.nextFloat() - 0.5f) * 0.6f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            color = EMBER_COLORS[random.nextInt(EMBER_COLORS.size)],
        )
    }
    val sparkles = List(FATHERS_SPARKLE_COUNT) {
        FathersSparkle(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            size = 2f + random.nextFloat() * 4f,
            risePerFrame = 0.35f + random.nextFloat() * 0.65f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.04f + random.nextFloat() * 0.05f,
        )
    }
    return FathersScene(icons, stars, embers, sparkles)
}

/**
 * Full-screen Father's Day navy/gold icons for the newest message in a
 * thread. [messageKey] identifies the newest message (conversation +
 * id); [body] is its text. The first message seen after entering the
 * thread never plays.
 */
@Composable
fun FathersDayOverlay(messageKey: String?, body: String?) {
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
    var elapsedMs by remember { mutableLongStateOf(FATHERS_EFFECT_MS) }

    LaunchedEffect(messageKey, body) {
        when {
            !initialized -> {
                initialized = true
                seenKey = messageKey
            }
            messageKey != null && messageKey != seenKey -> {
                seenKey = messageKey
                if (!reduceMotion && body != null && fathersDayTrigger(body)) {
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
            if (elapsedMs >= FATHERS_EFFECT_MS) break
        }
    }
    if (elapsedMs >= FATHERS_EFFECT_MS) return

    val scene = remember(playSeed) { makeFathersScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < FATHERS_FADE_IN_MS -> elapsedMs.toFloat() / FATHERS_FADE_IN_MS
            elapsedMs > FATHERS_EFFECT_MS - FATHERS_FADE_OUT_MS ->
                1f - (elapsedMs - (FATHERS_EFFECT_MS - FATHERS_FADE_OUT_MS)).toFloat() /
                    FATHERS_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawFathersGlow(globalAlpha)
        scene.sparkles.forEach { drawFathersSparkle(it, frames, globalAlpha, unit) }
        scene.embers.forEach { drawRisingEmber(it, frames, globalAlpha, unit) }
        scene.stars.forEach { drawMetalStar(it, frames, globalAlpha, unit) }
        scene.icons.forEach { drawDadIcon(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawFathersGlow(globalAlpha: Float) {
    val glow = globalAlpha * 0.65f
    drawRect(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFF1E40AF).copy(alpha = 0.45f),
                0.45f to Color(0xFF0F172A).copy(alpha = 0.25f),
                1f to Color.Transparent,
            ),
            center = Offset(size.width * 0.5f, size.height * 0.85f),
            radius = size.maxDimension * 0.72f,
        ),
        alpha = glow,
    )
    drawRect(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFF59E0B).copy(alpha = 0.28f),
                1f to Color.Transparent,
            ),
            center = Offset(size.width * 0.5f, size.height * 0.96f),
            radius = size.maxDimension * 0.45f,
        ),
        alpha = glow,
    )
}

private fun DrawScope.drawDadIcon(
    icon: DadIcon,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = icon.startY * size.height - icon.risePerFrame * unit * frames
    if (y < -90f * unit || y > size.height + 120f * unit) return
    val x = icon.baseX * size.width +
        sin(frames * icon.swayFreq + icon.phase) * icon.swayAmp * unit
    val scaleIn = (0.2f + 0.025f * frames).coerceAtMost(1f)
    val eased = 1f - (1f - scaleIn).pow(3)
    val iconSize = icon.size * unit
    translate(x, y) {
        rotate(
            (icon.rot + icon.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            scale(scaleX = eased, scaleY = eased, pivot = Offset.Zero) {
                when (icon.type) {
                    DadIconType.TIE -> drawTie(iconSize, globalAlpha)
                    DadIconType.WRENCH -> drawWrench(iconSize, globalAlpha)
                    DadIconType.TROPHY -> drawTrophy(iconSize, globalAlpha)
                }
            }
        }
    }
}

private fun DrawScope.drawTie(iconSize: Float, globalAlpha: Float) {
    val brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0f to Color(0xFF1D4ED8),
            0.5f to Color(0xFF2563EB),
            1f to Color(0xFF1E3A8A),
        ),
        startY = -iconSize,
        endY = iconSize,
    )
    val knot = Path().apply {
        moveTo(-iconSize * 0.24f, -iconSize * 0.95f)
        lineTo(iconSize * 0.24f, -iconSize * 0.95f)
        lineTo(iconSize * 0.14f, -iconSize * 0.55f)
        lineTo(-iconSize * 0.14f, -iconSize * 0.55f)
        close()
    }
    drawPath(knot, brush, alpha = globalAlpha * 0.95f)
    val blade = Path().apply {
        moveTo(-iconSize * 0.14f, -iconSize * 0.52f)
        lineTo(iconSize * 0.14f, -iconSize * 0.52f)
        lineTo(iconSize * 0.34f, iconSize * 0.45f)
        lineTo(0f, iconSize * 0.95f)
        lineTo(-iconSize * 0.34f, iconSize * 0.45f)
        close()
    }
    drawPath(blade, brush, alpha = globalAlpha * 0.95f)
    drawLine(
        color = Color(0xFFFBBF24).copy(alpha = 0.85f),
        start = Offset(-iconSize * 0.18f, -iconSize * 0.05f),
        end = Offset(iconSize * 0.24f, iconSize * 0.22f),
        strokeWidth = (iconSize * 0.12f).coerceAtLeast(1.5f),
        alpha = globalAlpha,
    )
}

private fun DrawScope.drawWrench(iconSize: Float, globalAlpha: Float) {
    drawLine(
        color = Color(0xFFCBD5E1),
        start = Offset(-iconSize * 0.55f, iconSize * 0.55f),
        end = Offset(iconSize * 0.42f, -iconSize * 0.42f),
        strokeWidth = (iconSize * 0.28f).coerceAtLeast(3f),
        cap = StrokeCap.Round,
        alpha = globalAlpha * 0.95f,
    )
    drawArc(
        color = Color(0xFFE2E8F0),
        startAngle = 36f,
        sweepAngle = 198f,
        useCenter = true,
        topLeft = Offset(
            iconSize * 0.48f - iconSize * 0.34f,
            -iconSize * 0.48f - iconSize * 0.34f,
        ),
        size = Size(iconSize * 0.68f, iconSize * 0.68f),
        alpha = globalAlpha * 0.95f,
    )
}

private fun DrawScope.drawTrophy(iconSize: Float, globalAlpha: Float) {
    val brush = Brush.linearGradient(
        colorStops = arrayOf(
            0f to Color(0xFFFEF08A),
            0.5f to Color(0xFFF59E0B),
            1f to Color(0xFFB45309),
        ),
        start = Offset(-iconSize * 0.5f, -iconSize * 0.6f),
        end = Offset(iconSize * 0.5f, iconSize * 0.6f),
    )
    val cup = Path().apply {
        moveTo(-iconSize * 0.46f, -iconSize * 0.58f)
        lineTo(iconSize * 0.46f, -iconSize * 0.58f)
        quadraticBezierTo(iconSize * 0.42f, iconSize * 0.15f, 0f, iconSize * 0.22f)
        quadraticBezierTo(-iconSize * 0.42f, iconSize * 0.15f, -iconSize * 0.46f, -iconSize * 0.58f)
        close()
    }
    drawPath(cup, brush, alpha = globalAlpha * 0.95f)
    drawRect(
        brush = brush,
        topLeft = Offset(-iconSize * 0.11f, iconSize * 0.2f),
        size = Size(iconSize * 0.22f, iconSize * 0.34f),
        alpha = globalAlpha * 0.95f,
    )
    drawRect(
        brush = brush,
        topLeft = Offset(-iconSize * 0.34f, iconSize * 0.52f),
        size = Size(iconSize * 0.68f, iconSize * 0.18f),
        alpha = globalAlpha * 0.95f,
    )
}

private fun DrawScope.drawMetalStar(
    star: MetalStar,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (star.startY * size.height - star.risePerFrame * unit * frames)
        .mod(size.height + 80f * unit) - 40f * unit
    val x = star.startX * size.width
    val outer = star.outerR * unit
    val inner = outer * 0.45f
    translate(x, y) {
        rotate(
            (star.rot + star.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            val path = Path()
            for (i in 0 until 10) {
                val radius = if (i % 2 == 0) outer else inner
                val angle = (PI / 5f) * i - PI / 2f
                val point = Offset(
                    (cos(angle) * radius).toFloat(),
                    (sin(angle) * radius).toFloat(),
                )
                if (i == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
            }
            path.close()
            val color = if (star.gold) Color(0xFFFBBF24) else Color(0xFF60A5FA)
            drawPath(path, color.copy(alpha = 0.35f), alpha = globalAlpha)
            scale(scaleX = 0.82f, scaleY = 0.82f, pivot = Offset.Zero) {
                drawPath(path, color, alpha = globalAlpha * 0.88f)
            }
        }
    }
}

private fun DrawScope.drawRisingEmber(
    ember: RisingEmber,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (ember.startY * size.height - ember.risePerFrame * unit * frames)
        .mod(size.height + 40f * unit) - 20f * unit
    val x = ember.startX * size.width +
        (ember.vxPerFrame + sin(frames * 0.03f + ember.phase) * 0.55f) * unit * frames
    drawCircle(
        color = ember.color.copy(alpha = 0.35f),
        radius = ember.radius * 2.2f * unit,
        center = Offset(x, y),
        alpha = globalAlpha,
    )
    drawCircle(
        color = ember.color,
        radius = ember.radius * unit,
        center = Offset(x, y),
        alpha = globalAlpha * 0.85f,
    )
}

private fun DrawScope.drawFathersSparkle(
    sparkle: FathersSparkle,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val pulse = sin(frames * sparkle.twinkleSpeed + sparkle.phase).coerceAtLeast(0f)
    val alpha = globalAlpha * pulse * 0.85f
    if (alpha <= 0.02f) return
    val y = (sparkle.startY * size.height - sparkle.risePerFrame * unit * frames)
        .mod(size.height + 32f * unit) - 16f * unit
    val x = sparkle.startX * size.width
    val s = sparkle.size * pulse * 1.8f * unit
    translate(x, y) {
        val path = Path().apply {
            moveTo(0f, -s)
            quadraticBezierTo(0f, 0f, s, 0f)
            quadraticBezierTo(0f, 0f, 0f, s)
            quadraticBezierTo(0f, 0f, -s, 0f)
            quadraticBezierTo(0f, 0f, 0f, -s)
            close()
        }
        drawPath(path, Color(0xFFFDE68A), alpha = alpha)
    }
}
