/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.graphics.Paint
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — good night screen effect in the conversation
 * when a message is sent or received containing one of the trigger
 * phrases from the effect she supplied ("Good night", "Goodnight",
 * "GN", "Sweet dreams", "Nighty night", "Sleep tight", "Sleep well",
 * or the sleepy emoji), ported from that canvas effect to native
 * Compose drawing: a glowing crescent moon, twinkling stars, shooting
 * stars, fluffy night clouds, leaping sheep, and drifting "Zzz"
 * letters.
 *
 * Same rules as the fireworks effect: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch, and plays only for a message that arrives
 * while the thread is open — opening a thread whose last message
 * matches does not replay it.
 */
private val GOOD_NIGHT_TRIGGERS = listOf(
    "good night",
    "goodnight",
    "gn",
    "sweet dreams",
    "nighty night",
    "sleep tight",
    "sleep well",
)

/** True when [body] contains a good night trigger as whole words. */
fun goodNightTrigger(body: String): Boolean {
    if (body.contains("💤")) return true
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return GOOD_NIGHT_TRIGGERS.any { padded.contains(" $it ") }
}

private const val STAR_COUNT = 70
private const val CLOUD_COUNT = 6
private const val ZZZ_COUNT = 7
private const val FIREFLY_COUNT = 20
private const val EFFECT_MS = 6_200L
private const val FADE_IN_MS = 700L
private const val FADE_OUT_MS = 1_300L
private const val RISE_MS = 1_800L
private const val GLOW = 0.85f

private val STAR_COLORS = listOf(
    Color(0xFFE0E7FF),
    Color(0xFFFEF3C7),
    Color(0xFFBAE6FD),
    Color.White,
)

private class NightStar(
    val x: Float,
    val y: Float,
    val radius: Float,
    val fourPoint: Boolean,
    val phase: Float,
    val speed: Float,
    val color: Color,
)

private class ShootingStar(
    val startFrame: Float,
    val x: Float,
    val y: Float,
    val length: Float,
    val speed: Float,
    val angle: Float,
)

private class NightCloud(
    val startX: Float,
    val y: Float,
    val scale: Float,
    val vx: Float,
    val alpha: Float,
)

private class DreamSheep(
    val startFrame: Float,
    val speed: Float,
    val baseY: Float,
    val arcHeight: Float,
    val scale: Float,
)

private class FloatingZzz(
    val x: Float,
    val startY: Float,
    val size: Float,
    val vy: Float,
    val swayPhase: Float,
    val lifeOffset: Float,
    val maxLife: Float,
    val char: String,
)

private class DreamFirefly(
    val x: Float,
    val startY: Float,
    val radius: Float,
    val vy: Float,
    val phase: Float,
    val speed: Float,
    val color: Color,
)

private class NightScene(
    val stars: List<NightStar>,
    val shooting: List<ShootingStar>,
    val clouds: List<NightCloud>,
    val sheep: List<DreamSheep>,
    val zzz: List<FloatingZzz>,
    val fireflies: List<DreamFirefly>,
)

private fun makeNightScene(seed: Long): NightScene {
    val random = Random(seed)
    val stars = List(STAR_COUNT) {
        NightStar(
            x = random.nextFloat(),
            y = random.nextFloat() * 0.85f,
            radius = 0.8f + random.nextFloat() * 2.2f,
            fourPoint = random.nextFloat() < 0.24f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            speed = 0.025f + random.nextFloat() * 0.045f,
            color = STAR_COLORS[random.nextInt(STAR_COLORS.size)],
        )
    }
    val shooting = List(3) { index ->
        ShootingStar(
            startFrame = index * 110f + random.nextFloat() * 50f,
            x = 0.15f + random.nextFloat() * 0.55f,
            y = 0.06f + random.nextFloat() * 0.28f,
            length = 90f + random.nextFloat() * 70f,
            speed = 8.5f + random.nextFloat() * 4f,
            angle = 0.42f + random.nextFloat() * 0.2f,
        )
    }
    val clouds = List(CLOUD_COUNT) {
        NightCloud(
            startX = random.nextFloat() * 1.3f - 0.15f,
            y = 0.14f + random.nextFloat() * 0.44f,
            scale = 0.7f + random.nextFloat() * 0.7f,
            vx = 0.25f + random.nextFloat() * 0.35f,
            alpha = 0.25f + random.nextFloat() * 0.3f,
        )
    }
    val sheep = List(2) { index ->
        DreamSheep(
            startFrame = index * 150f,
            speed = 0.0042f + random.nextFloat() * 0.0018f,
            baseY = 0.58f + random.nextFloat() * 0.16f,
            arcHeight = 95f + random.nextFloat() * 45f,
            scale = 0.85f + random.nextFloat() * 0.3f,
        )
    }
    val zzz = List(ZZZ_COUNT) {
        FloatingZzz(
            x = 0.12f + random.nextFloat() * 0.76f,
            startY = 0.35f + random.nextFloat() * 0.5f,
            size = 12f + random.nextFloat() * 14f,
            vy = 0.55f + random.nextFloat() * 0.6f,
            swayPhase = random.nextFloat() * (2 * PI).toFloat(),
            lifeOffset = random.nextFloat() * 160f,
            maxLife = 160f + random.nextFloat() * 110f,
            char = if (random.nextFloat() < 0.45f) "Z" else "z",
        )
    }
    val fireflies = List(FIREFLY_COUNT) {
        DreamFirefly(
            x = random.nextFloat(),
            startY = random.nextFloat(),
            radius = 1.6f + random.nextFloat() * 2.4f,
            vy = 0.22f + random.nextFloat() * 0.38f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            speed = 0.03f + random.nextFloat() * 0.04f,
            color = if (random.nextFloat() < 0.5f) Color(0xFFC7D2FE) else Color(0xFFFDE68A),
        )
    }
    return NightScene(stars, shooting, clouds, sheep, zzz, fireflies)
}

/**
 * Full-screen good night sky for the newest message in a thread.
 * [messageKey] identifies the newest message (conversation + id);
 * [body] is its text. The first message seen after entering the thread
 * never plays.
 */
@Composable
fun GoodNightOverlay(messageKey: String?, body: String?) {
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
                if (!reduceMotion && body != null && goodNightTrigger(body)) {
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

    val scene = remember(playSeed) { makeNightScene(playSeed) }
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

        scene.stars.forEach { drawNightStar(it, frames, globalAlpha, unit) }
        drawCrescentMoon(frames, globalAlpha)
        scene.shooting.forEach { drawShootingStar(it, frames, globalAlpha, unit) }
        scene.clouds.forEach { drawNightCloud(it, frames, globalAlpha, unit) }
        scene.sheep.forEach { drawDreamSheep(it, frames, globalAlpha, unit) }
        scene.zzz.forEach { drawFloatingZzz(it, frames, globalAlpha, unit) }
        scene.fireflies.forEach { drawDreamFirefly(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawNightStar(star: NightStar, frames: Float, globalAlpha: Float, unit: Float) {
    val twinkle = 0.25f + 0.75f * abs(sin(frames * star.speed + star.phase))
    val alpha = twinkle * globalAlpha * GLOW
    if (alpha <= 0.02f) return
    val center = Offset(star.x * size.width, star.y * size.height)
    if (star.fourPoint) {
        val s = star.radius * 2.4f * (0.75f + twinkle * 0.35f) * unit
        val path = Path().apply {
            moveTo(center.x, center.y - s)
            quadraticTo(center.x, center.y, center.x + s, center.y)
            quadraticTo(center.x, center.y, center.x, center.y + s)
            quadraticTo(center.x, center.y, center.x - s, center.y)
            quadraticTo(center.x, center.y, center.x, center.y - s)
            close()
        }
        drawPath(path, star.color, alpha = alpha)
    } else {
        drawCircle(star.color, radius = star.radius * unit, center = center, alpha = alpha)
    }
}

private fun DrawScope.drawCrescentMoon(frames: Float, globalAlpha: Float) {
    val rise = (frames * 16.666f / RISE_MS).coerceIn(0f, 1f)
    val eased = 1f - (1f - rise) * (1f - rise) * (1f - rise)
    val moon = Offset(size.width * 0.8f, size.height * (0.28f - eased * 0.08f))
    val r = size.minDimension * 0.082f

    val haloR = r * 4.2f
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFE0E7FF).copy(alpha = 0.34f * GLOW * globalAlpha),
            0.45f to Color(0xFF818CF8).copy(alpha = 0.14f * GLOW * globalAlpha),
            1f to Color.Transparent,
            center = moon,
            radius = haloR,
        ),
        radius = haloR,
        center = moon,
        blendMode = BlendMode.Plus,
    )

    // Crescent: moon disc with an offset circle cut out of it.
    val crescent = Path().apply {
        addOval(Rect(moon.x - r, moon.y - r, moon.x + r, moon.y + r))
    }
    val cut = Path().apply {
        val cx = moon.x + r * 0.42f
        val cy = moon.y - r * 0.28f
        val cr = r * 0.88f
        addOval(Rect(cx - cr, cy - cr, cx + cr, cy + cr))
    }
    val result = Path()
    result.op(crescent, cut, PathOperation.Difference)
    drawPath(
        path = result,
        brush = Brush.radialGradient(
            0f to Color(0xFFFEFCE8),
            0.65f to Color(0xFFFDE68A),
            1f to Color(0xFFE0E7FF),
            center = Offset(moon.x - r * 0.25f, moon.y - r * 0.25f),
            radius = r,
        ),
        alpha = globalAlpha * (0.35f + GLOW * 0.65f).coerceAtMost(1f),
    )
}

private fun DrawScope.drawShootingStar(
    star: ShootingStar,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val age = frames - star.startFrame
    if (age < 0f) return
    val alpha = (1f - age * 0.022f).coerceIn(0f, 1f)
    if (alpha <= 0f) return
    val head = Offset(
        star.x * size.width + cos(star.angle) * star.speed * age * unit,
        star.y * size.height + sin(star.angle) * star.speed * age * unit,
    )
    val tail = Offset(
        head.x - cos(star.angle) * star.length * unit,
        head.y - sin(star.angle) * star.length * unit,
    )
    drawLine(
        brush = Brush.linearGradient(
            0f to Color.White,
            0.35f to Color(0xFFBAE6FD).copy(alpha = 0.75f),
            1f to Color.Transparent,
            start = head,
            end = tail,
        ),
        start = head,
        end = tail,
        strokeWidth = 2.4f * unit,
        cap = StrokeCap.Round,
        alpha = alpha * globalAlpha * GLOW,
    )
    drawCircle(
        Color.White,
        radius = 2.6f * unit,
        center = head,
        alpha = alpha * globalAlpha * GLOW,
    )
}

private fun DrawScope.drawNightCloud(
    cloud: NightCloud,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val w = 128f * cloud.scale * unit
    val h = 44f * cloud.scale * unit
    val span = size.width + w * 2.4f
    var x = cloud.startX * size.width + cloud.vx * frames * unit
    x = ((x + w * 1.2f) % span + span) % span - w * 1.2f
    val y = cloud.y * size.height
    val brush = Brush.verticalGradient(
        0f to Color(0xFFA5B4FC).copy(alpha = 0.58f),
        0.55f to Color(0xFF475569).copy(alpha = 0.55f),
        1f to Color(0xFF1E293B).copy(alpha = 0.55f),
        startY = y - h * 0.75f,
        endY = y + h * 0.65f,
    )
    val alpha = globalAlpha * cloud.alpha
    translate(left = x, top = y) {
        drawCircle(brush, radius = h * 0.56f, center = Offset(-w * 0.28f, h * 0.12f), alpha = alpha)
        drawCircle(brush, radius = h * 0.7f, center = Offset(-w * 0.05f, -h * 0.18f), alpha = alpha)
        drawCircle(brush, radius = h * 0.6f, center = Offset(w * 0.22f, -h * 0.02f), alpha = alpha)
        drawCircle(brush, radius = h * 0.45f, center = Offset(w * 0.38f, h * 0.18f), alpha = alpha)
        drawRoundRect(
            brush = brush,
            topLeft = Offset(-w * 0.38f, h * 0.05f),
            size = Size(w * 0.82f, h * 0.56f),
            cornerRadius = CornerRadius(h * 0.28f, h * 0.28f),
            alpha = alpha,
        )
    }
}

private fun DrawScope.drawDreamSheep(
    sheep: DreamSheep,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val progress = (frames - sheep.startFrame) * sheep.speed
    if (progress < 0f || progress >= 1f) return
    val x = -60f * unit + (size.width + 130f * unit) * progress
    val jump = sin(progress * PI.toFloat())
    val y = sheep.baseY * size.height - jump * sheep.arcHeight * unit
    val tilt = -cos(progress * PI.toFloat()) * 0.22f * 180f / PI.toFloat()
    val alpha = globalAlpha * (jump * 1.6f).coerceAtMost(1f)
    translate(left = x, top = y) {
        rotate(degrees = tilt, pivot = Offset.Zero) {
            val s = sheep.scale * unit
            // Little legs.
            val legs = Path().apply {
                moveTo(-10f * s, 8f * s)
                lineTo(-14f * s, 18f * s)
                moveTo(-3f * s, 9f * s)
                lineTo(-4f * s, 19f * s)
                moveTo(6f * s, 9f * s)
                lineTo(10f * s, 18f * s)
                moveTo(12f * s, 7f * s)
                lineTo(17f * s, 16f * s)
            }
            drawPath(
                legs,
                Color(0xFF94A3B8),
                alpha = alpha,
                style = Stroke(width = 3f * s, cap = StrokeCap.Round),
            )
            // Fluffy wool body.
            val wool = Color(0xFFF1F5F9)
            drawCircle(wool, radius = 11f * s, center = Offset(-10f * s, 0f), alpha = alpha)
            drawCircle(wool, radius = 13f * s, center = Offset(0f, -6f * s), alpha = alpha)
            drawCircle(wool, radius = 11f * s, center = Offset(10f * s, -1f * s), alpha = alpha)
            drawCircle(wool, radius = 11f * s, center = Offset(0f, 4f * s), alpha = alpha)
            // Sleepy dark head and ear.
            drawOval(
                Color(0xFF334155),
                topLeft = Offset(11f * s, -11.5f * s),
                size = Size(18f * s, 15f * s),
                alpha = alpha,
            )
            drawOval(
                Color(0xFF334155),
                topLeft = Offset(10f * s, -11.5f * s),
                size = Size(10f * s, 5f * s),
                alpha = alpha,
            )
            // Closed sleepy eye.
            val eye = Path().apply {
                moveTo(19.5f * s, -3f * s)
                quadraticTo(22f * s, -1f * s, 24.5f * s, -3f * s)
            }
            drawPath(
                eye,
                Color(0xFFE2E8F0),
                alpha = alpha,
                style = Stroke(width = 1.4f * s, cap = StrokeCap.Round),
            )
        }
    }
}

private fun DrawScope.drawFloatingZzz(
    zzz: FloatingZzz,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val life = (frames + zzz.lifeOffset) % zzz.maxLife
    val p = life / zzz.maxLife
    val alpha = sin(p * PI.toFloat()) * 0.75f * globalAlpha
    if (alpha <= 0.02f) return
    val x = zzz.x * size.width + sin(frames * 0.025f + zzz.swayPhase) * 14f * unit
    val y = zzz.startY * size.height - zzz.vy * life * unit
    val paint = Paint().apply {
        isAntiAlias = true
        textSize = zzz.size * unit
        typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.DEFAULT,
            android.graphics.Typeface.BOLD,
        )
        color = Color(0xFFC7D2FE).copy(alpha = alpha).toArgb()
        setShadowLayer(10f * unit, 0f, 0f, Color(0xFF818CF8).copy(alpha = alpha).toArgb())
    }
    drawContext.canvas.nativeCanvas.drawText(zzz.char, x, y, paint)
}

private fun DrawScope.drawDreamFirefly(
    fly: DreamFirefly,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val span = size.height + 32f * unit
    var y = fly.startY * size.height - fly.vy * frames * unit
    y = ((y + 16f * unit) % span + span) % span - 16f * unit
    val x = fly.x * size.width + sin(frames * 0.018f + fly.phase) * 16f * unit
    val pulse = 0.25f + 0.75f * abs(sin(frames * fly.speed + fly.phase))
    drawCircle(
        fly.color,
        radius = fly.radius * unit,
        center = Offset(x, y),
        alpha = pulse * globalAlpha * 0.7f,
    )
}
