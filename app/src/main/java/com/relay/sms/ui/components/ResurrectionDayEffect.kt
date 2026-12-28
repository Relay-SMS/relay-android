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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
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
 * Kristin 2026-12-28 — Resurrection Day screen effect, separate from
 * the Easter effect at her request: no Easter wording triggers this
 * one. Triggers are the resurrection phrases from the effect she
 * supplied ("Happy Resurrection Day", "Resurrection Day", "He is
 * risen", "He has risen", "risen", "Empty tomb"); the file's Easter
 * phrases ("Happy Easter", "Easter Sunday", "easter") were removed
 * from this effect and stay with the Easter animation, and the
 * resurrection phrases were removed from Easter so the two never
 * both fire for one phrase. Ported from her canvas effect to native
 * Compose drawing: the empty tomb in a hillside at dawn, its stone
 * rolling aside, warm light glowing from within and spilling
 * forward, white lilies at the base, rising golden motes, and
 * drifting lily petals.
 *
 * Same rules as the other keyword effects: purely decorative, never
 * intercepts touches, carries no semantics, respects the system
 * reduce-motion switch and the Appearance message-effects toggle, and
 * plays for a message sent or received while the thread is open,
 * and once on opening for an unread match — never a replay.
 */
private val RESURRECTION_TRIGGERS = listOf(
    "happy resurrection day",
    "resurrection day",
    "he is risen",
    "he has risen",
    "risen",
    "empty tomb",
)

/** True when [body] contains a Resurrection Day trigger as whole words. */
fun resurrectionTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return RESURRECTION_TRIGGERS.any { padded.contains(" $it ") }
}

private const val MOTE_COUNT = 25
private const val PETAL_COUNT = 17
private const val RESURRECTION_EFFECT_MS = 7_200L
private const val RESURRECTION_FADE_IN_MS = 650L
private const val RESURRECTION_FADE_OUT_MS = 1_300L
private const val GLOW = 0.9f

private class ResurrectionMote(
    val x: Float,
    val startY: Float,
    val size: Float,
    val vy: Float,
    val vx: Float,
    val phase: Float,
    val twinkleSpeed: Float,
    val isStar: Boolean,
)

private class LilyPetal(
    val startX: Float,
    val startY: Float,
    val w: Float,
    val h: Float,
    val vx: Float,
    val vy: Float,
    val rot: Float,
    val rotSpeed: Float,
    val flip: Float,
    val flipSpeed: Float,
    val phase: Float,
    val color: Color,
)

private class ResurrectionScene(
    val motes: List<ResurrectionMote>,
    val petals: List<LilyPetal>,
)

private fun makeResurrectionScene(seed: Long): ResurrectionScene {
    val random = Random(seed)
    val motes = List(MOTE_COUNT) {
        ResurrectionMote(
            x = random.nextFloat(),
            startY = random.nextFloat(),
            size = 1.8f + random.nextFloat() * 3.8f,
            vy = 0.45f + random.nextFloat() * 0.9f,
            vx = (random.nextFloat() - 0.5f) * 0.4f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            twinkleSpeed = 0.04f + random.nextFloat() * 0.045f,
            isStar = random.nextFloat() < 0.38f,
        )
    }
    val petals = List(PETAL_COUNT) {
        LilyPetal(
            startX = random.nextFloat() * 1.15f - 0.075f,
            startY = random.nextFloat(),
            w = 7f + random.nextFloat() * 6f,
            h = 12f + random.nextFloat() * 8f,
            vx = 0.35f + random.nextFloat() * 0.6f,
            vy = 0.75f + random.nextFloat() * 0.9f,
            rot = random.nextFloat() * 360f,
            rotSpeed = (random.nextFloat() - 0.5f) * 2.58f,
            flip = random.nextFloat() * (2 * PI).toFloat(),
            flipSpeed = 0.035f + random.nextFloat() * 0.045f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            color = if (random.nextFloat() < 0.7f) {
                Color(0xFFFFFDF7)
            } else {
                Color(0xFFFEF3C7)
            },
        )
    }
    return ResurrectionScene(motes, petals)
}

/**
 * Full-screen effect overlay. [MessageEffectsHost] decides
 * when it plays; each new non-zero [playToken] plays it
 * once and seeds the scene.
 */
@Composable
fun ResurrectionDayOverlay(playToken: Long) {
    var playSeed by remember { mutableLongStateOf(0L) }
    var elapsedMs by remember { mutableLongStateOf(RESURRECTION_EFFECT_MS) }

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
            if (elapsedMs >= RESURRECTION_EFFECT_MS) break
        }
    }
    if (elapsedMs >= RESURRECTION_EFFECT_MS) return

    val scene = remember(playSeed) { makeResurrectionScene(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val frames = elapsedMs / 16.666f
        val globalAlpha = when {
            elapsedMs < RESURRECTION_FADE_IN_MS ->
                elapsedMs.toFloat() / RESURRECTION_FADE_IN_MS
            elapsedMs > RESURRECTION_EFFECT_MS - RESURRECTION_FADE_OUT_MS ->
                1f - (elapsedMs - (RESURRECTION_EFFECT_MS - RESURRECTION_FADE_OUT_MS))
                    .toFloat() / RESURRECTION_FADE_OUT_MS
            else -> 1f
        }.coerceIn(0f, 1f)
        val unit = size.minDimension / 400f
        // Stone rolls aside between 0.3s and 2.5s, per her file.
        val openProgress = ((elapsedMs - 300L) / 2_200f).coerceIn(0f, 1f)

        drawEmptyTombScene(frames, globalAlpha, openProgress)
        scene.motes.forEach { drawResurrectionMote(it, frames, globalAlpha, unit) }
        scene.petals.forEach { drawLilyPetal(it, frames, globalAlpha, unit) }
    }
}

private fun DrawScope.drawResurrectionMote(
    mote: ResurrectionMote,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val twinkle = 0.3f + 0.7f * abs(sin(frames * mote.twinkleSpeed + mote.phase))
    val alpha = globalAlpha * twinkle * (0.3f + GLOW * 0.7f).coerceAtMost(1f)
    if (alpha <= 0.02f) return
    val span = size.height + 40f * unit
    var y = mote.startY * size.height - mote.vy * frames * unit
    y = ((y + 20f * unit) % span + span) % span - 20f * unit
    val x = mote.x * size.width +
        (mote.vx * frames + sin(frames * 0.02f + mote.phase) * 12f) * unit
    drawCircle(
        color = Color(0xFFFBBF24).copy(alpha = 0.3f),
        radius = mote.size * 2.4f * unit,
        center = Offset(x, y),
        alpha = alpha,
    )
    if (mote.isStar) {
        val s = mote.size * 1.9f * unit
        val path = Path().apply {
            moveTo(x, y - s)
            quadraticTo(x, y, x + s, y)
            quadraticTo(x, y, x, y + s)
            quadraticTo(x, y, x - s, y)
            quadraticTo(x, y, x, y - s)
            close()
        }
        drawPath(path, Color(0xFFFEF3C7), alpha = alpha)
    } else {
        drawCircle(
            Color(0xFFFEF3C7),
            radius = mote.size * unit,
            center = Offset(x, y),
            alpha = alpha,
        )
    }
}

private fun DrawScope.drawLilyPetal(
    petal: LilyPetal,
    frames: Float,
    globalAlpha: Float,
    unit: Float,
) {
    val spanY = size.height + 60f * unit
    var y = petal.startY * size.height + petal.vy * frames * unit
    y = ((y + 30f * unit) % spanY + spanY) % spanY - 30f * unit
    val spanX = size.width + 100f * unit
    var x = petal.startX * size.width +
        (petal.vx * frames + sin(frames * 0.02f + petal.phase) * 16f) * unit
    x = ((x + 50f * unit) % spanX + spanX) % spanX - 50f * unit
    val w = petal.w * unit
    val h = petal.h * unit
    val flipScale = cos(petal.flip + petal.flipSpeed * frames)
        .let { if (abs(it) < 0.16f) 0.16f else it }
    translate(x, y) {
        rotate(petal.rot + petal.rotSpeed * frames, pivot = Offset.Zero) {
            val path = Path().apply {
                moveTo(0f, -h * 0.5f * flipScale)
                cubicTo(
                    w * 0.75f,
                    -h * 0.3f * flipScale,
                    w * 0.7f,
                    h * 0.45f * flipScale,
                    0f,
                    h * 0.5f * flipScale,
                )
                cubicTo(
                    -w * 0.7f,
                    h * 0.45f * flipScale,
                    -w * 0.75f,
                    -h * 0.3f * flipScale,
                    0f,
                    -h * 0.5f * flipScale,
                )
                close()
            }
            drawPath(path, petal.color, alpha = globalAlpha * 0.85f)
        }
    }
}

private fun DrawScope.drawEmptyTombScene(
    frames: Float,
    globalAlpha: Float,
    openProgress: Float,
) {
    val cx = size.width * 0.5f
    val baseY = size.height
    // Her file scales by min(width / 540, height / 620, 1.35) in
    // CSS pixels; minDimension / 540 keeps the same proportion of
    // a portrait phone or tablet thread.
    val scale = size.minDimension / 540f
    val archW = 132f * scale
    val archH = 152f * scale
    val tombBottomY = baseY - 22f * scale
    val tombCenterY = tombBottomY - archH * 0.48f
    val easedOpen = 1f - (1f - openProgress) * (1f - openProgress) * (1f - openProgress)
    val pulse = 0.95f + sin(frames * 0.025f) * 0.05f
    val lightAmt = 0.25f + 0.75f * easedOpen

    // Atmospheric dawn halo behind the hillside.
    val skyGlowR = size.maxDimension * 0.65f * pulse
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFFF4C4)
                .copy(alpha = 0.38f * GLOW * globalAlpha * lightAmt),
            0.32f to Color(0xFFFBBF24)
                .copy(alpha = 0.18f * GLOW * globalAlpha * lightAmt),
            0.62f to Color(0xFFF59E0B).copy(alpha = 0.07f * GLOW * globalAlpha),
            1f to Color.Transparent,
            center = Offset(cx, tombCenterY),
            radius = skyGlowR,
        ),
        radius = skyGlowR,
        center = Offset(cx, tombCenterY),
        blendMode = BlendMode.Plus,
    )

    // Distant rolling hills silhouette.
    val hills = Path().apply {
        moveTo(0f, baseY)
        lineTo(0f, tombBottomY - 26f * scale)
        quadraticTo(
            cx * 0.45f,
            tombBottomY - 120f * scale,
            cx,
            tombBottomY - 185f * scale,
        )
        quadraticTo(
            cx * 1.55f,
            tombBottomY - 120f * scale,
            size.width,
            tombBottomY - 24f * scale,
        )
        lineTo(size.width, baseY)
        close()
    }
    drawPath(
        path = hills,
        brush = Brush.verticalGradient(
            0f to Color(0xFF3D3732),
            1f to Color(0xFF1F1D1B),
            startY = tombBottomY - 190f * scale,
            endY = baseY,
        ),
        alpha = globalAlpha,
    )

    // Stone rock face surrounding the tomb entrance.
    val rock = Path().apply {
        moveTo(cx - archW * 1.55f, tombBottomY + 12f * scale)
        cubicTo(
            cx - archW * 1.48f,
            tombBottomY - archH * 1.05f,
            cx - archW * 0.65f,
            tombBottomY - archH * 1.42f,
            cx,
            tombBottomY - archH * 1.38f,
        )
        cubicTo(
            cx + archW * 0.72f,
            tombBottomY - archH * 1.4f,
            cx + archW * 1.48f,
            tombBottomY - archH * 0.95f,
            cx + archW * 1.62f,
            tombBottomY + 12f * scale,
        )
        close()
    }
    drawPath(
        path = rock,
        brush = Brush.verticalGradient(
            0f to Color(0xFF575049),
            0.65f to Color(0xFF3E3934),
            1f to Color(0xFF262320),
            startY = tombBottomY - archH * 1.38f,
            endY = tombBottomY,
        ),
        alpha = globalAlpha,
    )
    val rim = Path().apply {
        moveTo(cx - archW * 1.15f, tombBottomY - archH * 0.85f)
        quadraticTo(
            cx,
            tombBottomY - archH * 1.42f,
            cx + archW * 1.15f,
            tombBottomY - archH * 0.82f,
        )
    }
    drawPath(
        path = rim,
        color = Color(0xFFFEF3C7).copy(alpha = 0.22f * GLOW),
        style = Stroke(width = 2.5f * scale, cap = StrokeCap.Round),
        alpha = globalAlpha,
    )

    // Glowing archway opening.
    val arch = Path().apply {
        moveTo(cx - archW * 0.5f, tombBottomY)
        lineTo(cx - archW * 0.5f, tombBottomY - archH * 0.52f)
        arcTo(
            rect = Rect(
                cx - archW * 0.5f,
                tombBottomY - archH * 0.52f - archW * 0.5f,
                cx + archW * 0.5f,
                tombBottomY - archH * 0.52f + archW * 0.5f,
            ),
            startAngleDegrees = 180f,
            sweepAngleDegrees = 180f,
            forceMoveTo = false,
        )
        lineTo(cx + archW * 0.5f, tombBottomY)
        close()
    }
    drawPath(
        path = arch,
        brush = Brush.radialGradient(
            0f to Color(0xFFFFFDF0).copy(alpha = 0.98f * lightAmt),
            0.45f to Color(0xFFFDE047).copy(alpha = 0.78f * lightAmt),
            0.85f to Color(0xFFB45309).copy(alpha = 0.42f * lightAmt),
            1f to Color(0xFF26211C),
            center = Offset(cx, tombBottomY - archH * 0.44f),
            radius = archH * 0.9f,
        ),
        alpha = globalAlpha,
    )
    drawPath(
        path = arch,
        color = Color(0xFFFEF08A).copy(alpha = 0.35f),
        style = Stroke(width = 2f * scale),
        alpha = globalAlpha,
    )

    // Light spilling forward on the ground.
    if (easedOpen > 0.05f) {
        val spill = Path().apply {
            moveTo(cx - archW * 0.46f, tombBottomY)
            lineTo(cx + archW * 0.46f, tombBottomY)
            lineTo(cx + archW * 1.25f, baseY)
            lineTo(cx - archW * 1.25f, baseY)
            close()
        }
        drawPath(
            path = spill,
            brush = Brush.verticalGradient(
                0f to Color(0xFFFFF5C8).copy(alpha = 0.32f * GLOW * easedOpen),
                1f to Color.Transparent,
                startY = tombBottomY - archH * 0.4f,
                endY = baseY,
            ),
            alpha = globalAlpha,
            blendMode = BlendMode.Plus,
        )
    }

    // Ground terrace ledge.
    drawRect(
        brush = Brush.verticalGradient(
            0f to Color(0xFF36312C),
            1f to Color(0xFF1C1917),
            startY = tombBottomY,
            endY = baseY,
        ),
        topLeft = Offset(0f, tombBottomY),
        size = Size(size.width, baseY - tombBottomY),
        alpha = globalAlpha,
    )

    // Rolling stone disc, sliding and rotating to the right.
    val stoneR = archW * 0.55f
    val stoneX = cx + archW * 1.18f * easedOpen
    val stoneY = tombBottomY - stoneR * 0.92f
    drawOval(
        color = Color.Black.copy(alpha = 0.42f),
        topLeft = Offset(stoneX - stoneR * 0.85f, stoneY + stoneR * 0.74f),
        size = Size(stoneR * 1.7f, stoneR * 0.32f),
        alpha = globalAlpha,
    )
    translate(stoneX, stoneY) {
        rotate(easedOpen * 140.4f, pivot = Offset.Zero) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to Color(0xFF8C8479),
                    0.55f to Color(0xFF665E55),
                    1f to Color(0xFF3D3731),
                    center = Offset(-stoneR * 0.3f, -stoneR * 0.3f),
                    radius = stoneR,
                ),
                radius = stoneR,
                center = Offset.Zero,
                alpha = globalAlpha,
            )
            drawArc(
                color = Color.White.copy(alpha = 0.08f),
                startAngle = 17f,
                sweepAngle = 86f,
                useCenter = false,
                topLeft = Offset(-stoneR * 0.68f, -stoneR * 0.68f),
                size = Size(stoneR * 1.36f, stoneR * 1.36f),
                style = Stroke(width = 2f * scale),
                alpha = globalAlpha,
            )
            drawArc(
                color = Color.White.copy(alpha = 0.08f),
                startAngle = 126f,
                sweepAngle = 92f,
                useCenter = false,
                topLeft = Offset(-stoneR * 0.42f, -stoneR * 0.42f),
                size = Size(stoneR * 0.84f, stoneR * 0.84f),
                style = Stroke(width = 2f * scale),
                alpha = globalAlpha,
            )
        }
    }

    // White lilies at the base of the tomb.
    drawSideLily(
        center = Offset(cx - archW * 0.95f, tombBottomY - 6f * scale),
        size = 22f * scale,
        rotation = -14.3f,
        globalAlpha = globalAlpha,
    )
    drawSideLily(
        center = Offset(cx - archW * 0.72f, tombBottomY + 2f * scale),
        size = 16f * scale,
        rotation = 10.3f,
        globalAlpha = globalAlpha,
    )
    drawSideLily(
        center = Offset(cx + archW * 0.66f, tombBottomY + 3f * scale),
        size = 15f * scale,
        rotation = -8.6f,
        globalAlpha = globalAlpha,
    )
}

private fun DrawScope.drawSideLily(
    center: Offset,
    size: Float,
    rotation: Float,
    globalAlpha: Float,
) {
    translate(center.x, center.y) {
        rotate(rotation, pivot = Offset.Zero) {
            // Green leaf blades.
            rotate(-37f, pivot = Offset(-size * 0.55f, size * 0.35f)) {
                drawOval(
                    color = Color(0xFF3F6212),
                    topLeft = Offset(-size * 0.73f, -size * 0.2f),
                    size = Size(size * 0.36f, size * 1.1f),
                    alpha = globalAlpha,
                )
            }
            rotate(37f, pivot = Offset(size * 0.55f, size * 0.35f)) {
                drawOval(
                    color = Color(0xFF3F6212),
                    topLeft = Offset(size * 0.37f, -size * 0.2f),
                    size = Size(size * 0.36f, size * 1.1f),
                    alpha = globalAlpha,
                )
            }
            // Six white petals.
            repeat(6) { petal ->
                rotate(petal * 60f, pivot = Offset.Zero) {
                    val path = Path().apply {
                        moveTo(0f, 0f)
                        cubicTo(
                            -size * 0.3f,
                            -size * 0.25f,
                            -size * 0.25f,
                            -size * 0.78f,
                            0f,
                            -size,
                        )
                        cubicTo(
                            size * 0.25f,
                            -size * 0.78f,
                            size * 0.3f,
                            -size * 0.25f,
                            0f,
                            0f,
                        )
                        close()
                    }
                    drawPath(
                        path = path,
                        brush = Brush.verticalGradient(
                            0f to Color.White,
                            0.65f to Color(0xFFFFFDF7),
                            1f to Color(0xFFFEF3C7),
                            startY = -size,
                            endY = 0f,
                        ),
                        alpha = globalAlpha,
                    )
                }
            }
            drawCircle(
                Color(0xFFF59E0B),
                radius = size * 0.16f,
                center = Offset.Zero,
                alpha = globalAlpha,
            )
        }
    }
}
