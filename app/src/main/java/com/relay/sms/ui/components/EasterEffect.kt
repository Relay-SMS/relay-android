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
import androidx.compose.ui.graphics.BlendMode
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
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Easter / Resurrection Day screen effect in the
 * conversation when a message is sent or received containing one of the
 * trigger keywords/phrases from the effect she supplied ("Happy Easter",
 * "Resurrection Day", "He is risen", "He has risen", "Easter Sunday",
 * "risen", "spring"), ported from that canvas effect to native Compose
 * drawing: blooming white Easter lilies, pastel tulips, cherry blossoms
 * and daisies drifting up, fluttering petals, golden light motes, and a
 * soft dawn wash. No bunnies or eggs, per her file.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch, and plays only for a message that arrives while
 * the thread is open — opening a thread whose last message matches does
 * not replay it.
 */
private val EASTER_TRIGGERS = listOf(
    "happy resurrection day",
    "resurrection day",
    "happy easter",
    "easter sunday",
    "easter",
    "he is risen",
    "he has risen",
    "risen",
    "spring",
)

/** True when [body] contains an Easter trigger as whole words. */
fun easterTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return EASTER_TRIGGERS.any { padded.contains(" $it ") }
}

private class TulipColors(val main: Color, val light: Color, val dark: Color)

private val TULIP_COLORS = listOf(
    TulipColors(Color(0xFFC4B5FD), Color(0xFFEDE9FE), Color(0xFF8B5CF6)),
    TulipColors(Color(0xFFFBCFE8), Color(0xFFFDF2F8), Color(0xFFF472B6)),
    TulipColors(Color(0xFFFEF3C7), Color(0xFFFFFBEB), Color(0xFFFCD34D)),
    TulipColors(Color(0xFFFDE047), Color(0xFFFEF9C3), Color(0xFFEAB308)),
)

private val EASTER_PETAL_COLORS = listOf(
    Color(0xFFFFFDF7),
    Color(0xFFFBCFE8),
    Color(0xFFDDD6FE),
    Color(0xFFFEF3C7),
    Color(0xFFFCE7F3),
    Color(0xFFFDE68A),
)

private enum class FlowerKind { LILY, TULIP, CHERRY, DAISY }

private const val FLOWER_COUNT = 18
private const val EASTER_PETAL_COUNT = 31
private const val MOTE_COUNT = 26
private const val EASTER_EFFECT_MS = 6_000L
private const val EASTER_FADE_IN_MS = 650L
private const val EASTER_FADE_OUT_MS = 1_300L

private class SpringFlower(
    val baseX: Float,
    val startY: Float,
    val kind: FlowerKind,
    val size: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
    val colors: TulipColors,
)

private class EasterPetal(
    val startX: Float,
    val startY: Float,
    val width: Float,
    val height: Float,
    val vx: Float,
    val fallPerFrame: Float,
    val rotZ: Float,
    val rotSpeed: Float,
    val flip: Float,
    val flipSpeed: Float,
    val phase: Float,
    val color: Color,
)

private class GoldenMote(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val phase: Float,
    val twinkleSpeed: Float,
    val isStar: Boolean,
)

private class EasterScene(
    val flowers: List<SpringFlower>,
    val petals: List<EasterPetal>,
    val motes: List<GoldenMote>,
)

private fun makeEasterScene(seed: Long): EasterScene {
    val random = Random(seed)
    val flowers = List(FLOWER_COUNT) { index ->
        val spread = 1f / (FLOWER_COUNT + 1)
        val roll = random.nextFloat()
        val kind = when {
            roll < 0.38f -> FlowerKind.LILY
            roll < 0.72f -> FlowerKind.TULIP
            random.nextFloat() < 0.5f -> FlowerKind.CHERRY
            else -> FlowerKind.DAISY
        }
        SpringFlower(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 1.15f,
            startY = 1.05f + random.nextFloat() * 0.35f,
            kind = kind,
            size = if (kind == FlowerKind.LILY) {
                22f + random.nextFloat() * 14f
            } else {
                18f + random.nextFloat() * 12f
            },
            risePerFrame = 0.85f + random.nextFloat() * 0.95f,
            swayAmp = 14f + random.nextFloat() * 24f,
            swayFreq = 0.014f + random.nextFloat() * 0.012f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = (random.nextFloat() - 0.5f) * 0.4f,
            rotSpeed = (random.nextFloat() - 0.5f) * 0.01f,
            colors = TULIP_COLORS[random.nextInt(TULIP_COLORS.size)],
        )
    }
    val petals = List(EASTER_PETAL_COUNT) {
        EasterPetal(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            width = 7f + random.nextFloat() * 7f,
            height = 11f + random.nextFloat() * 7f,
            vx = 0.45f + random.nextFloat() * 0.85f,
            fallPerFrame = 0.85f + random.nextFloat() * 1.15f,
            rotZ = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.06f,
            flip = random.nextFloat() * (2 * PI).toFloat(),
            flipSpeed = 0.04f + random.nextFloat() * 0.05f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            color = EASTER_PETAL_COLORS[random.nextInt(EASTER_PETAL_COLORS.size)],
        )
    }
    val motes = List(MOTE_COUNT) {
        GoldenMote(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            size = 1.8f + random.nextFloat() * 3.8f,
            risePerFrame = 0.4f + random.nextFloat() * 0.75f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.04f + random.nextFloat() * 0.05f,
            isStar = random.nextFloat() < 0.4f,
        )
    }
    return EasterScene(flowers, petals, motes)
}

/**
 * Full-screen Easter flowers/dawn for the newest message in a thread.
 * [messageKey] identifies the newest message (conversation + id); [body]
 * is its text. The first message seen after entering the thread never
 * plays.
 */
@Composable
fun EasterOverlay(messageKey: String?, body: String?) {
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
    var elapsedMs by remember { mutableLongStateOf(EASTER_EFFECT_MS) }

    LaunchedEffect(messageKey, body) {
        when {
            !initialized -> {
                initialized = true
                seenKey = messageKey
            }
            messageKey != null && messageKey != seenKey -> {
                seenKey = messageKey
                if (!reduceMotion && body != null && easterTrigger(body)) {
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
            if (elapsedMs >= EASTER_EFFECT_MS) break
        }
    }
    if (elapsedMs >= EASTER_EFFECT_MS) return

    val scene = remember(playSeed) { makeEasterScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < EASTER_FADE_IN_MS -> elapsedMs.toFloat() / EASTER_FADE_IN_MS
            elapsedMs > EASTER_EFFECT_MS - EASTER_FADE_OUT_MS ->
                1f - (elapsedMs - (EASTER_EFFECT_MS - EASTER_FADE_OUT_MS)).toFloat() /
                    EASTER_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawDawnGlow(frames, globalAlpha)
        scene.motes.forEach { drawMote(it, frames, globalAlpha, unit) }
        scene.petals.forEach { drawEasterPetal(it, frames, globalAlpha, unit) }
        scene.flowers.forEach { drawFlower(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawDawnGlow(frames: Float, globalAlpha: Float) {
    // Smooth radial dawn wash from the lower horizon, no rays/starburst.
    val pulse = 0.94f + sin(frames * 0.016f) * 0.06f
    val center = Offset(size.width * 0.5f, size.height * 0.9f)
    val maxRadius = size.maxDimension * 0.85f * pulse
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFFFFAE0).copy(alpha = 0.29f),
                0.28f to Color(0xFFFDE047).copy(alpha = 0.12f),
                0.58f to Color(0xFFD8B4FE).copy(alpha = 0.07f),
                1f to Color.Transparent,
            ),
            center = center,
            radius = maxRadius,
        ),
        radius = maxRadius,
        center = center,
        alpha = globalAlpha,
        blendMode = BlendMode.Plus,
    )
    val blushCenter = Offset(size.width * 0.5f, size.height)
    val blushRadius = size.maxDimension * 0.52f * pulse
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFFFF5D2).copy(alpha = 0.19f),
                0.5f to Color(0xFFFBCFE8).copy(alpha = 0.06f),
                1f to Color.Transparent,
            ),
            center = blushCenter,
            radius = blushRadius,
        ),
        radius = blushRadius,
        center = blushCenter,
        alpha = globalAlpha,
        blendMode = BlendMode.Plus,
    )
}

private fun DrawScope.drawFlower(
    flower: SpringFlower,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = flower.startY * size.height - flower.risePerFrame * unit * frames
    if (y < -90f * unit || y > size.height + 130f * unit) return
    val x = flower.baseX * size.width +
        sin(frames * flower.swayFreq + flower.phase) * flower.swayAmp * unit
    val bloom = (0.15f + 0.018f * frames).coerceAtMost(1f)
    val easedBloom = 1f - (1f - bloom).pow(3)
    val flowerSize = flower.size * unit
    translate(x, y) {
        rotate(
            (flower.rot + flower.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            scale(scaleX = easedBloom, scaleY = easedBloom, pivot = Offset.Zero) {
                when (flower.kind) {
                    FlowerKind.LILY -> drawLily(flowerSize, globalAlpha, unit)
                    FlowerKind.TULIP -> drawTulip(flowerSize, flower.colors, globalAlpha, unit)
                    FlowerKind.CHERRY -> drawBlossom(flowerSize, true, globalAlpha)
                    FlowerKind.DAISY -> drawBlossom(flowerSize, false, globalAlpha)
                }
            }
        }
    }
}

private fun DrawScope.drawLily(flowerSize: Float, globalAlpha: Float, unit: Float) {
    // Soft green leaf backing accents.
    for (i in 0 until 3) {
        rotate((360f / 3f) * i + 28f, pivot = Offset.Zero) {
            drawOval(
                color = Color(0xFF86EFAC).copy(alpha = 0.55f),
                topLeft = Offset(-flowerSize * 0.16f, -flowerSize * 1.14f),
                size = Size(flowerSize * 0.32f, flowerSize * 0.84f),
                alpha = globalAlpha,
            )
        }
    }
    // Six white trumpet petals with golden ribs.
    for (i in 0 until 6) {
        rotate((360f / 6f) * i, pivot = Offset.Zero) {
            val path = Path().apply {
                moveTo(0f, 0f)
                cubicTo(
                    -flowerSize * 0.34f,
                    -flowerSize * 0.25f,
                    -flowerSize * 0.28f,
                    -flowerSize * 0.82f,
                    0f,
                    -flowerSize * 1.05f,
                )
                cubicTo(
                    flowerSize * 0.28f,
                    -flowerSize * 0.82f,
                    flowerSize * 0.34f,
                    -flowerSize * 0.25f,
                    0f,
                    0f,
                )
                close()
            }
            drawPath(
                path = path,
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0f to Color.White,
                        0.72f to Color(0xFFFFFDF7),
                        1f to Color(0xFFFEF9C3),
                    ),
                    startY = -flowerSize,
                    endY = 0f,
                ),
                alpha = globalAlpha * 0.95f,
            )
            drawLine(
                color = Color(0xFFFDE68A).copy(alpha = 0.42f),
                start = Offset(0f, -flowerSize * 0.08f),
                end = Offset(0f, -flowerSize * 0.78f),
                strokeWidth = 1f * unit,
                alpha = globalAlpha,
            )
        }
    }
    // Golden stamens and center.
    for (i in 0 until 5) {
        val angle = (2 * PI / 5) * i - PI / 2
        val end = Offset(
            (cos(angle) * flowerSize * 0.32f).toFloat(),
            (sin(angle) * flowerSize * 0.32f).toFloat(),
        )
        drawLine(
            color = Color(0xFFFCD34D),
            start = Offset.Zero,
            end = end,
            strokeWidth = 1.4f * unit,
            alpha = globalAlpha,
        )
        drawCircle(Color(0xFFF59E0B), flowerSize * 0.08f, end, alpha = globalAlpha)
    }
    drawCircle(Color(0xFFFEF08A), flowerSize * 0.14f, Offset.Zero, alpha = globalAlpha)
}

private fun DrawScope.drawTulip(
    flowerSize: Float,
    colors: TulipColors,
    globalAlpha: Float,
    unit: Float,
) {
    // Curved stem and side leaf.
    val stem = Path().apply {
        moveTo(0f, flowerSize * 0.35f)
        quadraticBezierTo(
            flowerSize * 0.12f,
            flowerSize * 0.9f,
            -flowerSize * 0.06f,
            flowerSize * 1.4f,
        )
    }
    drawPath(
        stem,
        Color(0xFF6EE7B7).copy(alpha = 0.72f),
        alpha = globalAlpha,
        style = Stroke(width = maxOf(2f * unit, flowerSize * 0.1f)),
    )
    val leaf = Path().apply {
        moveTo(0f, flowerSize * 1.05f)
        quadraticBezierTo(
            flowerSize * 0.6f,
            flowerSize * 0.72f,
            flowerSize * 0.52f,
            flowerSize * 0.32f,
        )
        quadraticBezierTo(flowerSize * 0.2f, flowerSize * 0.62f, 0f, flowerSize * 1.05f)
        close()
    }
    drawPath(leaf, Color(0xFF6EE7B7).copy(alpha = 0.58f), alpha = globalAlpha)

    val brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0f to colors.light,
            0.55f to colors.main,
            1f to colors.dark,
        ),
        startY = -flowerSize,
        endY = flowerSize * 0.45f,
    )
    val left = Path().apply {
        moveTo(0f, flowerSize * 0.4f)
        cubicTo(
            -flowerSize * 0.78f,
            flowerSize * 0.28f,
            -flowerSize * 0.72f,
            -flowerSize * 0.62f,
            -flowerSize * 0.26f,
            -flowerSize * 0.85f,
        )
        quadraticBezierTo(-flowerSize * 0.06f, -flowerSize * 0.45f, 0f, flowerSize * 0.4f)
        close()
    }
    val right = Path().apply {
        moveTo(0f, flowerSize * 0.4f)
        cubicTo(
            flowerSize * 0.78f,
            flowerSize * 0.28f,
            flowerSize * 0.72f,
            -flowerSize * 0.62f,
            flowerSize * 0.26f,
            -flowerSize * 0.85f,
        )
        quadraticBezierTo(flowerSize * 0.06f, -flowerSize * 0.45f, 0f, flowerSize * 0.4f)
        close()
    }
    val center = Path().apply {
        moveTo(0f, flowerSize * 0.42f)
        cubicTo(
            -flowerSize * 0.45f,
            flowerSize * 0.15f,
            -flowerSize * 0.36f,
            -flowerSize * 0.68f,
            0f,
            -flowerSize * 0.96f,
        )
        cubicTo(
            flowerSize * 0.36f,
            -flowerSize * 0.68f,
            flowerSize * 0.45f,
            flowerSize * 0.15f,
            0f,
            flowerSize * 0.42f,
        )
        close()
    }
    drawPath(left, brush, alpha = globalAlpha * 0.95f)
    drawPath(right, brush, alpha = globalAlpha * 0.95f)
    drawPath(center, brush, alpha = globalAlpha * 0.95f)
}

private fun DrawScope.drawBlossom(flowerSize: Float, isCherry: Boolean, globalAlpha: Float) {
    val petalCount = if (isCherry) 5 else 8
    val colorTop = if (isCherry) Color(0xFFFCE7F3) else Color.White
    val colorBot = if (isCherry) Color(0xFFF472B6) else Color(0xFFFEF9C3)
    for (i in 0 until petalCount) {
        rotate((360f / petalCount) * i, pivot = Offset.Zero) {
            val brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0f to Color.White,
                    0.45f to colorTop,
                    1f to colorBot,
                ),
                startY = -flowerSize,
                endY = 0f,
            )
            if (isCherry) {
                val path = Path().apply {
                    moveTo(0f, 0f)
                    cubicTo(
                        -flowerSize * 0.42f,
                        -flowerSize * 0.25f,
                        -flowerSize * 0.36f,
                        -flowerSize * 0.92f,
                        0f,
                        -flowerSize * 0.85f,
                    )
                    cubicTo(
                        flowerSize * 0.36f,
                        -flowerSize * 0.92f,
                        flowerSize * 0.42f,
                        -flowerSize * 0.25f,
                        0f,
                        0f,
                    )
                    close()
                }
                drawPath(path, brush, alpha = globalAlpha * 0.95f)
            } else {
                drawOval(
                    brush = brush,
                    topLeft = Offset(-flowerSize * 0.2f, -flowerSize * 0.98f),
                    size = Size(flowerSize * 0.4f, flowerSize * 0.92f),
                    alpha = globalAlpha * 0.95f,
                )
            }
        }
    }
    drawCircle(Color(0xFFFCD34D), flowerSize * 0.22f, Offset.Zero, alpha = globalAlpha)
}

private fun DrawScope.drawEasterPetal(
    petal: EasterPetal,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (petal.startY * size.height + petal.fallPerFrame * unit * frames)
        .mod(size.height + 60f * unit) - 30f * unit
    val x = (
        petal.startX * size.width + petal.vx * unit * frames +
            sin(frames * 0.025f + petal.phase) * 0.75f * unit * frames
        )
        .mod(size.width + 100f * unit) - 50f * unit
    val flipScale = cos(petal.flip + petal.flipSpeed * frames)
    val scaleY = if (abs(flipScale) < 0.16f) 0.16f else flipScale
    val width = petal.width * unit
    val height = petal.height * unit
    translate(x, y) {
        rotate((petal.rotZ + petal.rotSpeed * frames) * 180f / PI.toFloat(), pivot = Offset.Zero) {
            scale(scaleX = 1f, scaleY = scaleY, pivot = Offset.Zero) {
                val path = Path().apply {
                    moveTo(0f, -height * 0.5f)
                    cubicTo(width * 0.8f, -height * 0.3f, width * 0.72f, height * 0.45f, 0f, height * 0.5f)
                    cubicTo(-width * 0.72f, height * 0.45f, -width * 0.8f, -height * 0.3f, 0f, -height * 0.5f)
                    close()
                }
                drawPath(path, petal.color, alpha = globalAlpha * 0.86f)
            }
        }
    }
}

private fun DrawScope.drawMote(
    mote: GoldenMote,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val twinkle = 0.3f + 0.7f * abs(sin(frames * mote.twinkleSpeed + mote.phase))
    val alpha = globalAlpha * twinkle * 0.87f
    if (alpha <= 0.02f) return
    val y = (mote.startY * size.height - mote.risePerFrame * unit * frames)
        .mod(size.height + 36f * unit) - 18f * unit
    val x = mote.startX * size.width + sin(frames * 0.02f + mote.phase) * 0.45f * unit * frames
    val moteSize = mote.size * unit
    translate(x, y) {
        if (mote.isStar) {
            val s = moteSize * 1.9f
            val path = Path().apply {
                moveTo(0f, -s)
                quadraticBezierTo(0f, 0f, s, 0f)
                quadraticBezierTo(0f, 0f, 0f, s)
                quadraticBezierTo(0f, 0f, -s, 0f)
                quadraticBezierTo(0f, 0f, 0f, -s)
                close()
            }
            drawPath(path, Color(0xFFFEF08A), alpha = alpha)
        } else {
            drawCircle(Color(0xFFFEF08A), moteSize, Offset.Zero, alpha = alpha)
        }
    }
}
