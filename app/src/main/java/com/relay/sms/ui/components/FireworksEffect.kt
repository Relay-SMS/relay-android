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
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Kristin 2026-12-28 — fireworks screen effect in the conversation when a
 * message is sent or received containing one of her trigger phrases
 * ("Happy New Year", "Fireworks", "Boom", "Celebrate", "4th of July",
 * "Independence Day", "Congratulations", "Congrats"), ported from the
 * canvas effect she supplied to native Compose drawing. More holiday
 * effects are coming; each gets its
 * own trigger + overlay like this one.
 *
 * The overlay is purely decorative: it never intercepts touches, carries
 * no semantics, respects the system reduce-motion switch, and plays only
 * for a message that arrives while the thread is open — opening a thread
 * whose last message matches does not replay it.
 */
private val FIREWORKS_TRIGGERS = listOf(
    "happy new year",
    "fireworks",
    "firework",
    "boom",
    "celebrate",
    "4th of july",
    "fourth of july",
    "independence day",
    "congratulations",
    "congrats",
)

/** True when [body] contains a fireworks trigger as whole words. */
fun fireworksTrigger(body: String): Boolean {
    val normalized = body.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
    if (normalized.isEmpty()) return false
    val padded = " $normalized "
    return FIREWORKS_TRIGGERS.any { padded.contains(" $it ") }
}

private val PALETTES = listOf(
    listOf(Color(0xFFFFD166), Color(0xFFFFF3B0), Color(0xFFFF9F1C), Color.White),
    listOf(Color(0xFF4CC9F0), Color(0xFF8AB4F8), Color(0xFFC2E7FF), Color.White),
    listOf(Color(0xFFFF4D8D), Color(0xFFFF8FA3), Color(0xFFFFD6E0), Color.White),
    listOf(Color(0xFFA855F7), Color(0xFFD8B4FE), Color(0xFF60A5FA), Color.White),
    listOf(Color(0xFF34D399), Color(0xFF6EE7B7), Color(0xFFFEF08A), Color.White),
)

private const val BURST_COUNT = 6
private const val BURST_STAGGER_MS = 260L
private const val ROCKET_MS = 620L
private const val PARTICLE_MS = 1_500L
private const val EFFECT_MS = BURST_STAGGER_MS * (BURST_COUNT - 1) + ROCKET_MS + PARTICLE_MS

private class Burst(
    val startMs: Long,
    val targetX: Float,
    val targetY: Float,
    val palette: List<Color>,
    val particles: List<Particle>,
)

private class Particle(
    val angle: Float,
    val speed: Float,
    val color: Color,
    val radius: Float,
    val ember: Boolean,
)

private fun makeBursts(seed: Long): List<Burst> {
    val random = Random(seed)
    return List(BURST_COUNT) { index ->
        val palette = PALETTES[random.nextInt(PALETTES.size)]
        val particles = buildList {
            val count = 48 + random.nextInt(26)
            repeat(count) { i ->
                add(
                    Particle(
                        angle = (2 * PI / count * i + (random.nextFloat() - 0.5f) * 0.16f).toFloat(),
                        speed = 2.8f + random.nextFloat() * 4.8f,
                        color = palette[random.nextInt(palette.size)],
                        radius = 2f + random.nextFloat() * 2.2f,
                        ember = false,
                    ),
                )
            }
            repeat(24) {
                add(
                    Particle(
                        angle = random.nextFloat() * (2 * PI).toFloat(),
                        speed = 0.8f + random.nextFloat() * 2.4f,
                        color = palette.last(),
                        radius = 1.2f + random.nextFloat() * 1.4f,
                        ember = true,
                    ),
                )
            }
        }
        Burst(
            startMs = index * BURST_STAGGER_MS,
            targetX = 0.16f + random.nextFloat() * 0.68f,
            targetY = 0.16f + random.nextFloat() * 0.36f,
            palette = palette,
            particles = particles,
        )
    }
}

/**
 * Full-screen fireworks for the newest message in a thread. [messageKey]
 * identifies the newest message (conversation + id); [body] is its text.
 * The first message seen after entering the thread never plays.
 */
@Composable
fun FireworksOverlay(messageKey: String?, body: String?) {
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
                if (!reduceMotion && body != null && fireworksTrigger(body)) {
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

    val bursts = remember(playSeed) { makeBursts(playSeed) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(20f),
    ) {
        val scale = size.minDimension / 400f
        bursts.forEach { burst ->
            val local = elapsedMs - burst.startMs
            if (local < 0) return@forEach
            val target = Offset(burst.targetX * size.width, burst.targetY * size.height)
            if (local < ROCKET_MS) {
                val t = local.toFloat() / ROCKET_MS
                val eased = 1f - (1f - t) * (1f - t)
                val head = Offset(target.x, size.height + 20f + (target.y - size.height - 20f) * eased)
                drawLine(
                    color = burst.palette[0].copy(alpha = 0.75f),
                    start = Offset(head.x, head.y + 46f * scale),
                    end = head,
                    strokeWidth = 2.5f * scale,
                    cap = StrokeCap.Round,
                )
                drawCircle(Color.White, radius = 3f * scale, center = head)
            } else {
                val age = (local - ROCKET_MS).toFloat()
                val frames = age / 16.666f
                if (age < 320f) {
                    val flashT = age / 320f
                    drawCircle(
                        color = burst.palette[0].copy(alpha = 0.28f * (1f - flashT)),
                        radius = (14f + 120f * flashT) * scale,
                        center = target,
                        blendMode = BlendMode.Plus,
                    )
                }
                burst.particles.forEach { particle ->
                    val decay = if (particle.ember) 0.024f else 0.0145f
                    val alpha = (1f - decay * frames).coerceIn(0f, 1f)
                    if (alpha <= 0f) return@forEach
                    val drag = if (particle.ember) 0.965f else 0.972f
                    val dragPow = Math.pow(drag.toDouble(), frames.toDouble()).toFloat()
                    val travel = particle.speed * scale * (1f - dragPow) / (1f - drag)
                    val gravity = (if (particle.ember) 0.05f else 0.075f) * scale * frames * frames / 2f
                    val pos = Offset(
                        target.x + cos(particle.angle) * travel,
                        target.y + sin(particle.angle) * travel + gravity,
                    )
                    val tail = Offset(
                        pos.x - cos(particle.angle) * particle.radius * 3f * scale,
                        pos.y - sin(particle.angle) * particle.radius * 3f * scale,
                    )
                    drawLine(
                        color = particle.color.copy(alpha = alpha * 0.55f),
                        start = tail,
                        end = pos,
                        strokeWidth = particle.radius * 0.85f * scale,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(
                        color = particle.color.copy(alpha = alpha),
                        radius = particle.radius * scale,
                        center = pos,
                    )
                }
            }
        }
    }
}
