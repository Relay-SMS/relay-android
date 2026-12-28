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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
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
 * Kristin 2026-12-28 — Mother's Day screen effect in the conversation
 * when a message is sent or received containing one of the trigger
 * keywords/phrases from the effect she supplied ("Happy Mother's Day",
 * "Mother's Day", "Love you Mom", "Best mom", "Thanks Mom",
 * "Thank you Mom", "mom", "mama"), ported from that canvas effect to
 * native Compose drawing: a soft pastel rainbow arc sweeping in,
 * blooming carnations and daisies drifting up, fluttering petals,
 * golden sparkles, and cute buzzing honey bees.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays only for a message that arrives while the thread is open —
 * opening a thread whose last message matches does not replay it.
 * Note "love you mom" also matches the Valentine effect; both play.
 */
private val MOTHERS_DAY_TRIGGERS = listOf(
    "happy mother s day",
    "happy mothers day",
    "mother s day",
    "mothers day",
    "love you mom",
    "best mom",
    "thanks mom",
    "thank you mom",
    "mom",
    "mama",
)

/** True when [body] contains a Mother's Day trigger as whole words. */
fun mothersDayTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return MOTHERS_DAY_TRIGGERS.any { padded.contains(" $it ") }
}

private class MothersPalette(val top: Color, val mid: Color, val core: Color)

private val MOTHERS_PALETTES = listOf(
    MothersPalette(Color(0xFFFCE7F3), Color(0xFFF472B6), Color(0xFFBE185D)),
    MothersPalette(Color(0xFFFFE4E6), Color(0xFFFB7185), Color(0xFFE11D48)),
    MothersPalette(Color(0xFFEDE9FE), Color(0xFFC4B5FD), Color(0xFF7C3AED)),
    MothersPalette(Color(0xFFFEF9C3), Color(0xFFFDE047), Color(0xFFCA8A04)),
    MothersPalette(Color(0xFFFFEDD5), Color(0xFFFDBA74), Color(0xFFEA580C)),
)

private val MOTHERS_PETAL_COLORS = listOf(
    Color(0xFFFBCFE8),
    Color(0xFFFDE68A),
    Color(0xFFDDD6FE),
    Color(0xFFFED7AA),
    Color.White,
    Color(0xFFFECDD3),
)

private val RAINBOW_BANDS = listOf(
    Color(0xFFFB7185),
    Color(0xFFFDBA74),
    Color(0xFFFDE047),
    Color(0xFF86EFAC),
    Color(0xFF7DD3FC),
    Color(0xFFC4B5FD),
)

private const val MOTHERS_FLOWER_COUNT = 20
private const val BEE_COUNT = 5
private const val MOTHERS_PETAL_COUNT = 32
private const val MOTHERS_SPARKLE_COUNT = 24
private const val MOTHERS_EFFECT_MS = 6_200L
private const val MOTHERS_FADE_IN_MS = 650L
private const val MOTHERS_FADE_OUT_MS = 1_300L

private class GardenBloom(
    val baseX: Float,
    val startY: Float,
    val isCarnation: Boolean,
    val size: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
    val palette: MothersPalette,
)

private class HoneyBee(
    val dir: Float,
    val startX: Float,
    val baseY: Float,
    val vxPerFrame: Float,
    val bobAmp: Float,
    val bobFreq: Float,
    val phase: Float,
    val wingPhase: Float,
    val scale: Float,
)

private class MothersPetal(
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

private class MothersSparkle(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class MothersScene(
    val flowers: List<GardenBloom>,
    val bees: List<HoneyBee>,
    val petals: List<MothersPetal>,
    val sparkles: List<MothersSparkle>,
)

private fun makeMothersScene(seed: Long): MothersScene {
    val random = Random(seed)
    val flowers = List(MOTHERS_FLOWER_COUNT) { index ->
        val spread = 1f / (MOTHERS_FLOWER_COUNT + 1)
        GardenBloom(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 1.15f,
            startY = 1.04f + random.nextFloat() * 0.34f,
            isCarnation = random.nextFloat() < 0.55f,
            size = 18f + random.nextFloat() * 14f,
            risePerFrame = 0.78f + random.nextFloat() * 0.9f,
            swayAmp = 14f + random.nextFloat() * 24f,
            swayFreq = 0.015f + random.nextFloat() * 0.012f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = (random.nextFloat() - 0.5f) * 0.4f,
            rotSpeed = (random.nextFloat() - 0.5f) * 0.012f,
            palette = MOTHERS_PALETTES[random.nextInt(MOTHERS_PALETTES.size)],
        )
    }
    val bees = List(BEE_COUNT) {
        HoneyBee(
            dir = if (random.nextBoolean()) 1f else -1f,
            startX = random.nextFloat(),
            baseY = 0.2f + random.nextFloat() * 0.55f,
            vxPerFrame = 1.6f + random.nextFloat() * 1.4f,
            bobAmp = 18f + random.nextFloat() * 24f,
            bobFreq = 0.035f + random.nextFloat() * 0.025f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            wingPhase = random.nextFloat() * (2 * PI).toFloat(),
            scale = 0.85f + random.nextFloat() * 0.35f,
        )
    }
    val petals = List(MOTHERS_PETAL_COUNT) {
        MothersPetal(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            width = 6f + random.nextFloat() * 6f,
            height = 10f + random.nextFloat() * 6f,
            vx = 0.4f + random.nextFloat() * 0.7f,
            fallPerFrame = 0.8f + random.nextFloat() * 1.1f,
            rotZ = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.06f,
            flip = random.nextFloat() * (2 * PI).toFloat(),
            flipSpeed = 0.04f + random.nextFloat() * 0.05f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            color = MOTHERS_PETAL_COLORS[random.nextInt(MOTHERS_PETAL_COLORS.size)],
        )
    }
    val sparkles = List(MOTHERS_SPARKLE_COUNT) {
        MothersSparkle(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            size = 2f + random.nextFloat() * 4f,
            risePerFrame = 0.35f + random.nextFloat() * 0.65f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.04f + random.nextFloat() * 0.05f,
        )
    }
    return MothersScene(flowers, bees, petals, sparkles)
}

/**
 * Full-screen Mother's Day rainbow/flowers/bees for the newest message
 * in a thread. [messageKey] identifies the newest message (conversation
 * + id); [body] is its text. The first message seen after entering the
 * thread never plays.
 */
@Composable
fun MothersDayOverlay(messageKey: String?, body: String?) {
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
    var elapsedMs by remember { mutableLongStateOf(MOTHERS_EFFECT_MS) }

    LaunchedEffect(messageKey, body) {
        when {
            !initialized -> {
                initialized = true
                seenKey = messageKey
            }
            messageKey != null && messageKey != seenKey -> {
                seenKey = messageKey
                if (!reduceMotion && body != null && mothersDayTrigger(body)) {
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
            if (elapsedMs >= MOTHERS_EFFECT_MS) break
        }
    }
    if (elapsedMs >= MOTHERS_EFFECT_MS) return

    val scene = remember(playSeed) { makeMothersScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < MOTHERS_FADE_IN_MS -> elapsedMs.toFloat() / MOTHERS_FADE_IN_MS
            elapsedMs > MOTHERS_EFFECT_MS - MOTHERS_FADE_OUT_MS ->
                1f - (elapsedMs - (MOTHERS_EFFECT_MS - MOTHERS_FADE_OUT_MS)).toFloat() /
                    MOTHERS_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawRainbowArc(elapsedMs, globalAlpha, unit)
        scene.sparkles.forEach { drawMothersSparkle(it, frames, globalAlpha, unit) }
        scene.petals.forEach { drawMothersPetal(it, frames, globalAlpha, unit) }
        scene.flowers.forEach { drawGardenBloom(it, frames, globalAlpha, unit) }
        scene.bees.forEach { drawHoneyBee(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawRainbowArc(elapsedMs: Long, globalAlpha: Float, unit: Float) {
    val progress = (elapsedMs / 1_800f).coerceAtMost(1f)
    val eased = 1f - (1f - progress).pow(3)
    val center = Offset(size.width * 0.5f, size.height * 0.88f)
    val baseRadius = minOf(size.width * 0.62f, size.height * 0.78f)
    val bandWidth = (baseRadius * 0.048f).coerceIn(10f * unit, 24f * unit)
    // Sweep in from the left, matching the supplied effect's arc.
    val startAngle = 189f
    val sweepAngle = 162f * eased
    RAINBOW_BANDS.forEachIndexed { index, color ->
        val radius = baseRadius - index * bandWidth * 0.92f
        drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = Offset(center.x - radius, center.y - radius),
            size = Size(radius * 2f, radius * 2f),
            alpha = globalAlpha * 0.65f * 0.52f,
            style = Stroke(width = bandWidth, cap = StrokeCap.Round),
        )
    }
}

private fun DrawScope.drawGardenBloom(
    flower: GardenBloom,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = flower.startY * size.height - flower.risePerFrame * unit * frames
    if (y < -90f * unit || y > size.height + 130f * unit) return
    val x = flower.baseX * size.width +
        sin(frames * flower.swayFreq + flower.phase) * flower.swayAmp * unit
    val bloom = (0.15f + 0.02f * frames).coerceAtMost(1f)
    val easedBloom = 1f - (1f - bloom).pow(3)
    val flowerSize = flower.size * unit
    translate(x, y) {
        rotate(
            (flower.rot + flower.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            scale(scaleX = easedBloom, scaleY = easedBloom, pivot = Offset.Zero) {
                if (flower.isCarnation) {
                    drawCarnation(flowerSize, flower.palette, globalAlpha)
                } else {
                    drawMothersDaisy(flowerSize, flower.palette, globalAlpha)
                }
            }
        }
    }
}

private fun DrawScope.drawCarnation(
    flowerSize: Float,
    palette: MothersPalette,
    globalAlpha: Float,
) {
    for (ring in 0 until 2) {
        val count = if (ring == 0) 8 else 6
        val radius = if (ring == 0) flowerSize else flowerSize * 0.68f
        for (i in 0 until count) {
            rotate((360f / count) * i + ring * 20f, pivot = Offset.Zero) {
                val path = Path().apply {
                    moveTo(0f, 0f)
                    cubicTo(
                        -radius * 0.52f,
                        -radius * 0.35f,
                        -radius * 0.46f,
                        -radius * 1.02f,
                        0f,
                        -radius * 0.96f,
                    )
                    cubicTo(
                        radius * 0.46f,
                        -radius * 1.02f,
                        radius * 0.52f,
                        -radius * 0.35f,
                        0f,
                        0f,
                    )
                    close()
                }
                drawPath(
                    path = path,
                    brush = Brush.verticalGradient(
                        colorStops = arrayOf(
                            0f to palette.top,
                            0.45f to palette.mid,
                            1f to palette.core,
                        ),
                        startY = -radius,
                        endY = 0f,
                    ),
                    alpha = globalAlpha * 0.95f,
                )
            }
        }
    }
    drawCircle(Color(0xFFFDE68A), flowerSize * 0.2f, Offset.Zero, alpha = globalAlpha)
}

private fun DrawScope.drawMothersDaisy(
    flowerSize: Float,
    palette: MothersPalette,
    globalAlpha: Float,
) {
    for (i in 0 until 8) {
        rotate((360f / 8f) * i, pivot = Offset.Zero) {
            drawOval(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0f to Color.White,
                        1f to palette.top,
                    ),
                    startY = -flowerSize,
                    endY = 0f,
                ),
                topLeft = Offset(-flowerSize * 0.22f, -flowerSize * 1.04f),
                size = Size(flowerSize * 0.44f, flowerSize * 0.96f),
                alpha = globalAlpha * 0.95f,
            )
        }
    }
    drawCircle(Color(0xFFFBBF24), flowerSize * 0.26f, Offset.Zero, alpha = globalAlpha)
}

private fun DrawScope.drawHoneyBee(
    bee: HoneyBee,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val travel = bee.dir * bee.vxPerFrame * unit * frames
    val x = (bee.startX * size.width + travel).mod(size.width + 120f * unit) - 60f * unit
    val y = bee.baseY * size.height +
        sin(frames * bee.bobFreq + bee.phase) * bee.bobAmp * unit
    val beeScale = bee.scale * unit

    // Subtle dotted golden flight trail behind the bee.
    for (step in 1..9) {
        val backFrames = frames - step * 1.6f
        if (backFrames < 0f) break
        val trailX = x - bee.dir * bee.vxPerFrame * unit * step * 1.6f
        val trailY = bee.baseY * size.height +
            sin(backFrames * bee.bobFreq + bee.phase) * bee.bobAmp * unit
        drawCircle(
            color = Color(0xFFFDE047),
            radius = 1.1f * unit,
            center = Offset(trailX, trailY),
            alpha = globalAlpha * 0.35f * (1f - step / 10f),
        )
    }

    translate(x, y) {
        scale(scaleX = bee.dir * beeScale, scaleY = beeScale, pivot = Offset.Zero) {
            rotate(cos(frames * bee.bobFreq + bee.phase) * 8f, pivot = Offset.Zero) {
                val wingFlap = sin(bee.wingPhase + frames * 0.65f) * 26f
                // Translucent fluttering wings.
                rotate(-26f + wingFlap, pivot = Offset(-1f, -7f)) {
                    drawOval(
                        color = Color.White.copy(alpha = 0.68f),
                        topLeft = Offset(-13f, -15f),
                        size = Size(16f, 10f),
                        alpha = globalAlpha,
                    )
                }
                rotate(14f - wingFlap, pivot = Offset(2f, -7f)) {
                    drawOval(
                        color = Color.White.copy(alpha = 0.82f),
                        topLeft = Offset(-5f, -16f),
                        size = Size(18f, 10.4f),
                        alpha = globalAlpha,
                    )
                }
                // Tiny stinger.
                val stinger = Path().apply {
                    moveTo(-12f, 0f)
                    lineTo(-17f, 1.5f)
                    lineTo(-12f, 3f)
                    close()
                }
                drawPath(stinger, Color(0xFF1E1B18), alpha = globalAlpha)
                // Plump golden body with charcoal stripes.
                val body = Path().apply {
                    addOval(
                        Rect(
                            left = -12.5f,
                            top = -8.5f,
                            right = 12.5f,
                            bottom = 8.5f,
                        ),
                    )
                }
                drawPath(body, Color(0xFFFACC15), alpha = globalAlpha)
                clipPath(body) {
                    drawRect(
                        color = Color(0xFF26221E),
                        topLeft = Offset(-7f, -8.5f),
                        size = Size(3.2f, 17f),
                        alpha = globalAlpha,
                    )
                    drawRect(
                        color = Color(0xFF26221E),
                        topLeft = Offset(-1.2f, -8.5f),
                        size = Size(3.2f, 17f),
                        alpha = globalAlpha,
                    )
                }
                // Eye and blush cheek.
                drawCircle(Color(0xFF1E1B18), 1.8f, Offset(8f, -1.8f), alpha = globalAlpha)
                drawCircle(
                    Color(0xFFFB7185).copy(alpha = 0.75f),
                    1.6f,
                    Offset(6.5f, 2.2f),
                    alpha = globalAlpha,
                )
            }
        }
    }
}

private fun DrawScope.drawMothersPetal(
    petal: MothersPetal,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (petal.startY * size.height + petal.fallPerFrame * unit * frames)
        .mod(size.height + 48f * unit) - 24f * unit
    val x = (
        petal.startX * size.width + petal.vx * unit * frames +
            sin(frames * 0.024f + petal.phase) * 0.7f * unit * frames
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
                drawPath(path, petal.color, alpha = globalAlpha * 0.85f)
            }
        }
    }
}

private fun DrawScope.drawMothersSparkle(
    sparkle: MothersSparkle,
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
        drawPath(path, Color(0xFFFEF08A), alpha = alpha)
    }
}
