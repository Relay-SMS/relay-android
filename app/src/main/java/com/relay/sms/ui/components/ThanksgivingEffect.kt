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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — Thanksgiving screen effect in the conversation
 * when a message is sent or received containing one of the trigger
 * keywords/phrases from the effect she supplied ("Happy Thanksgiving",
 * "Thanksgiving", "Turkey Day", "thankful", "grateful", "autumn",
 * "fall leaves"), ported from that canvas effect to native Compose
 * drawing: swirling maple and oak leaves, mini pumpkins and acorns,
 * golden harvest sparkles, and a soft copper-amber glow.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays only for a message that arrives while the thread is open —
 * opening a thread whose last message matches does not replay it.
 */
private val THANKSGIVING_TRIGGERS = listOf(
    "happy thanksgiving",
    "thanksgiving",
    "turkey day",
    "thankful",
    "grateful",
    "autumn",
    "fall leaves",
)

/** True when [body] contains a Thanksgiving trigger as whole words. */
fun thanksgivingTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return THANKSGIVING_TRIGGERS.any { padded.contains(" $it ") }
}

private class LeafPalette(val main: Color, val vein: Color)

private val LEAF_PALETTES = listOf(
    LeafPalette(Color(0xFFD97706), Color(0xFFFEF3C7)),
    LeafPalette(Color(0xFFEA580C), Color(0xFFFFEDD5)),
    LeafPalette(Color(0xFFDC2626), Color(0xFFFEE2E2)),
    LeafPalette(Color(0xFFB45309), Color(0xFFFDE68A)),
    LeafPalette(Color(0xFFEAB308), Color(0xFFFEF9C3)),
)

private const val LEAF_COUNT = 34
private const val HARVEST_ITEM_COUNT = 10
private const val HARVEST_SPARKLE_COUNT = 24
private const val THANKSGIVING_EFFECT_MS = 6_400L
private const val THANKSGIVING_FADE_IN_MS = 650L
private const val THANKSGIVING_FADE_OUT_MS = 1_300L

private class AutumnLeaf(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val fallPerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
    val maple: Boolean,
    val palette: LeafPalette,
)

private class HarvestItem(
    val baseX: Float,
    val startY: Float,
    val pumpkin: Boolean,
    val size: Float,
    val risePerFrame: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val rot: Float,
    val rotSpeed: Float,
)

private class HarvestSparkle(
    val startX: Float,
    val startY: Float,
    val size: Float,
    val risePerFrame: Float,
    val phase: Float,
    val twinkleSpeed: Float,
)

private class ThanksgivingScene(
    val leaves: List<AutumnLeaf>,
    val harvestItems: List<HarvestItem>,
    val sparkles: List<HarvestSparkle>,
)

private fun makeThanksgivingScene(seed: Long): ThanksgivingScene {
    val random = Random(seed)
    val leaves = List(LEAF_COUNT) {
        AutumnLeaf(
            startX = random.nextFloat(),
            startY = random.nextFloat() * 1.2f - 0.2f,
            size = 11f + random.nextFloat() * 12f,
            fallPerFrame = 0.9f + random.nextFloat() * 1.15f,
            swayAmp = 1.0f + random.nextFloat() * 1.8f,
            swayFreq = 0.016f + random.nextFloat() * 0.014f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = random.nextFloat() * (2 * PI).toFloat(),
            rotSpeed = (random.nextFloat() - 0.5f) * 0.045f,
            maple = random.nextFloat() < 0.55f,
            palette = LEAF_PALETTES[random.nextInt(LEAF_PALETTES.size)],
        )
    }
    val harvestItems = List(HARVEST_ITEM_COUNT) { index ->
        val spread = 1f / (HARVEST_ITEM_COUNT + 1)
        HarvestItem(
            baseX = spread * (index + 1) + (random.nextFloat() - 0.5f) * spread * 1.1f,
            startY = 1.04f + random.nextFloat() * 0.28f,
            pumpkin = index % 2 == 0,
            size = 16f + random.nextFloat() * 11f,
            risePerFrame = 0.72f + random.nextFloat() * 0.8f,
            swayAmp = 10f + random.nextFloat() * 16f,
            swayFreq = 0.014f + random.nextFloat() * 0.01f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            rot = (random.nextFloat() - 0.5f) * 0.3f,
            rotSpeed = (random.nextFloat() - 0.5f) * 0.01f,
        )
    }
    val sparkles = List(HARVEST_SPARKLE_COUNT) {
        HarvestSparkle(
            startX = random.nextFloat(),
            startY = random.nextFloat(),
            size = 2f + random.nextFloat() * 4f,
            risePerFrame = 0.3f + random.nextFloat() * 0.6f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.035f + random.nextFloat() * 0.045f,
        )
    }
    return ThanksgivingScene(leaves, harvestItems, sparkles)
}

/**
 * Full-screen Thanksgiving autumn leaves for the newest message in a
 * thread. [messageKey] identifies the newest message (conversation +
 * id); [body] is its text. The first message seen after entering the
 * thread never plays.
 */
@Composable
fun ThanksgivingOverlay(messageKey: String?, body: String?) {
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
    var elapsedMs by remember { mutableLongStateOf(THANKSGIVING_EFFECT_MS) }

    LaunchedEffect(messageKey, body) {
        when {
            !initialized -> {
                initialized = true
                seenKey = messageKey
            }
            messageKey != null && messageKey != seenKey -> {
                seenKey = messageKey
                if (!reduceMotion && body != null && thanksgivingTrigger(body)) {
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
            if (elapsedMs >= THANKSGIVING_EFFECT_MS) break
        }
    }
    if (elapsedMs >= THANKSGIVING_EFFECT_MS) return

    val scene = remember(playSeed) { makeThanksgivingScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < THANKSGIVING_FADE_IN_MS ->
                elapsedMs.toFloat() / THANKSGIVING_FADE_IN_MS
            elapsedMs > THANKSGIVING_EFFECT_MS - THANKSGIVING_FADE_OUT_MS ->
                1f - (elapsedMs - (THANKSGIVING_EFFECT_MS - THANKSGIVING_FADE_OUT_MS))
                    .toFloat() / THANKSGIVING_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f

        drawHarvestGlow(globalAlpha)
        scene.sparkles.forEach { drawHarvestSparkle(it, frames, globalAlpha, unit) }
        scene.harvestItems.forEach { drawHarvestItem(it, frames, globalAlpha, unit) }
        scene.leaves.forEach { drawAutumnLeaf(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawHarvestGlow(globalAlpha: Float) {
    val glow = globalAlpha * 0.65f
    drawRect(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFEA580C).copy(alpha = 0.38f),
                0.45f to Color(0xFFB45309).copy(alpha = 0.22f),
                1f to Color.Transparent,
            ),
            center = Offset(size.width * 0.5f, size.height * 0.92f),
            radius = size.maxDimension * 0.72f,
        ),
        alpha = glow,
    )
    drawRect(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to Color(0xFFF59E0B).copy(alpha = 0.16f),
                1f to Color.Transparent,
            ),
            center = Offset(size.width * 0.5f, size.height * 0.45f),
            radius = size.maxDimension * 0.55f,
        ),
        alpha = glow,
    )
}

private fun DrawScope.drawAutumnLeaf(
    leaf: AutumnLeaf,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = (leaf.startY * size.height + leaf.fallPerFrame * unit * frames)
        .mod(size.height + 100f * unit) - 50f * unit
    val x = leaf.startX * size.width +
        sin(frames * leaf.swayFreq + leaf.phase) * leaf.swayAmp * unit * 14f
    val leafSize = leaf.size * unit
    translate(x, y) {
        rotate(
            (leaf.rot + leaf.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            if (leaf.maple) {
                drawMapleLeaf(leafSize, leaf.palette, globalAlpha)
            } else {
                drawOakLeaf(leafSize, leaf.palette, globalAlpha)
            }
        }
    }
}

private fun DrawScope.drawMapleLeaf(size: Float, palette: LeafPalette, globalAlpha: Float) {
    val path = Path().apply {
        moveTo(0f, size * 0.9f)
        lineTo(-size * 0.12f, size * 0.42f)
        lineTo(-size * 0.68f, size * 0.52f)
        lineTo(-size * 0.55f, size * 0.12f)
        lineTo(-size * 0.95f, -size * 0.16f)
        lineTo(-size * 0.42f, -size * 0.32f)
        lineTo(-size * 0.35f, -size * 0.72f)
        lineTo(0f, -size * 0.48f)
        lineTo(0f, -size)
        lineTo(size * 0.28f, -size * 0.46f)
        lineTo(size * 0.35f, -size * 0.72f)
        lineTo(size * 0.42f, -size * 0.32f)
        lineTo(size * 0.95f, -size * 0.16f)
        lineTo(size * 0.55f, size * 0.12f)
        lineTo(size * 0.68f, size * 0.52f)
        lineTo(size * 0.12f, size * 0.42f)
        close()
    }
    drawPath(path, palette.main, alpha = globalAlpha * 0.92f)
    drawLeafVein(size, palette, globalAlpha, -0.65f)
}

private fun DrawScope.drawOakLeaf(size: Float, palette: LeafPalette, globalAlpha: Float) {
    val path = Path().apply {
        moveTo(0f, size * 0.95f)
        cubicTo(
            -size * 0.55f,
            size * 0.65f,
            -size * 0.65f,
            size * 0.2f,
            -size * 0.38f,
            -size * 0.1f,
        )
        cubicTo(
            -size * 0.68f,
            -size * 0.35f,
            -size * 0.45f,
            -size * 0.8f,
            0f,
            -size,
        )
        cubicTo(
            size * 0.45f,
            -size * 0.8f,
            size * 0.68f,
            -size * 0.35f,
            size * 0.38f,
            -size * 0.1f,
        )
        cubicTo(
            size * 0.65f,
            size * 0.2f,
            size * 0.55f,
            size * 0.65f,
            0f,
            size * 0.95f,
        )
        close()
    }
    drawPath(path, palette.main, alpha = globalAlpha * 0.92f)
    drawLeafVein(size, palette, globalAlpha, -0.72f)
}

private fun DrawScope.drawLeafVein(
    size: Float,
    palette: LeafPalette,
    globalAlpha: Float,
    topFactor: Float,
) {
    drawLine(
        color = palette.vein.copy(alpha = 0.55f),
        start = Offset(0f, size * 1.15f),
        end = Offset(0f, size * topFactor),
        strokeWidth = (size * 0.08f).coerceAtLeast(1f),
        alpha = globalAlpha * 0.92f,
    )
}

private fun DrawScope.drawHarvestItem(
    item: HarvestItem,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val y = item.startY * size.height - item.risePerFrame * unit * frames
    if (y < -90f * unit || y > size.height + 120f * unit) return
    val x = item.baseX * size.width +
        sin(frames * item.swayFreq + item.phase) * item.swayAmp * unit
    val itemSize = item.size * unit
    translate(x, y) {
        rotate(
            (item.rot + item.rotSpeed * frames) * 180f / PI.toFloat(),
            pivot = Offset.Zero,
        ) {
            if (item.pumpkin) {
                drawPumpkin(itemSize, globalAlpha)
            } else {
                drawAcorn(itemSize, globalAlpha)
            }
        }
    }
}

private fun DrawScope.drawPumpkin(size: Float, globalAlpha: Float) {
    drawRect(
        color = Color(0xFF78350F),
        topLeft = Offset(-size * 0.12f, -size * 0.95f),
        size = Size(size * 0.24f, size * 0.42f),
        alpha = globalAlpha * 0.94f,
    )
    drawOval(
        color = Color(0xFFEA580C),
        topLeft = Offset(-size * 0.9f, -size * 0.62f),
        size = Size(size * 0.96f, size * 1.24f),
        alpha = globalAlpha * 0.94f,
    )
    drawOval(
        color = Color(0xFFEA580C),
        topLeft = Offset(-size * 0.06f, -size * 0.62f),
        size = Size(size * 0.96f, size * 1.24f),
        alpha = globalAlpha * 0.94f,
    )
    drawOval(
        brush = Brush.verticalGradient(
            colorStops = arrayOf(
                0f to Color(0xFFFB923C),
                1f to Color(0xFFC2410C),
            ),
            startY = -size * 0.66f,
            endY = size * 0.66f,
        ),
        topLeft = Offset(-size * 0.42f, -size * 0.66f),
        size = Size(size * 0.84f, size * 1.32f),
        alpha = globalAlpha * 0.94f,
    )
}

private fun DrawScope.drawAcorn(size: Float, globalAlpha: Float) {
    val body = Path().apply {
        moveTo(-size * 0.48f, -size * 0.1f)
        quadraticBezierTo(-size * 0.45f, size * 0.68f, 0f, size * 0.85f)
        quadraticBezierTo(size * 0.45f, size * 0.68f, size * 0.48f, -size * 0.1f)
        close()
    }
    drawPath(
        path = body,
        brush = Brush.linearGradient(
            colorStops = arrayOf(
                0f to Color(0xFFD97706),
                1f to Color(0xFF78350F),
            ),
            start = Offset(-size * 0.4f, -size * 0.2f),
            end = Offset(size * 0.4f, size * 0.8f),
        ),
        alpha = globalAlpha * 0.94f,
    )
    drawArc(
        color = Color(0xFF451A03),
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(-size * 0.58f, -size * 0.5f),
        size = Size(size * 1.16f, size * 0.64f),
        alpha = globalAlpha * 0.94f,
    )
    drawRect(
        color = Color(0xFF451A03),
        topLeft = Offset(-size * 0.08f, -size * 0.72f),
        size = Size(size * 0.16f, size * 0.3f),
        alpha = globalAlpha * 0.94f,
    )
}

private fun DrawScope.drawHarvestSparkle(
    sparkle: HarvestSparkle,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val pulse = sin(frames * sparkle.twinkleSpeed + sparkle.phase).coerceAtLeast(0f)
    val alpha = globalAlpha * pulse * 0.82f
    if (alpha <= 0.02f) return
    val y = (sparkle.startY * size.height - sparkle.risePerFrame * unit * frames)
        .mod(size.height + 32f * unit) - 16f * unit
    val x = sparkle.startX * size.width
    val s = sparkle.size * pulse * 1.8f * unit
    translate(x, y) {
        drawCircle(
            color = Color(0xFFF59E0B).copy(alpha = 0.3f),
            radius = s * 1.6f,
            center = Offset.Zero,
            alpha = alpha,
        )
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
