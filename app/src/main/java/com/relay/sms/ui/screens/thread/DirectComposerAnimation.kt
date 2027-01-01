/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.ui.theme.placeholderColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Kristin 2026-12-30 — the Relay direct composer choreography, ported
 * from her `relay_direct_connection_animations.html` — Kristin
 * approved the mockup's exact glass-gradient border look
 * (2026-12-30 23:32 EST), so the beam/settled colours below are
 * the HTML's literal values, on Relay's existing pill:
 *
 *  - a blue beam sweeps the input pill's border, 0–1400ms;
 *  - the placeholder glides "Relay message" up and out (300–780ms)
 *    while "Relay direct" glides up and in overlapping it
 *    (460–1060ms);
 *  - the send/mic circle pulses to 1.07 with a ring emanating
 *    from 4dp outside it, expanding and fading, 900–1450ms;
 *  - settled direct keeps NO blue border on the pill (Kristin
 *    2026-12-31, overriding the mockup's settled-direct tint: the
 *    sweep is transition-only and the settled pill returns to its
 *    normal border);
 *  - dropping back to encrypted SMS is a quiet 200ms placeholder
 *    crossfade — no sweep, no pulse.
 *
 * It plays only on the transition INTO direct while the thread is
 * open. Recomposing, or re-entering a thread that is already direct,
 * shows the normal pill with no replay: the first composition never
 * animates, and a flip inside [DIRECT_COMPOSER_SETTLE_MS] of first
 * composition is entry hydration (the direct state starts false and
 * resolves once the conversation loads), not a connection the user
 * watched happen — a genuine connect needs the setup exchange, which
 * takes seconds, so the grace cannot eat a real one.
 */

/** Entry-hydration grace: no enter animation inside this window. */
internal const val DIRECT_COMPOSER_SETTLE_MS = 750L

/** Border sweep duration (mockup: 0–1400ms). */
internal const val DIRECT_SWEEP_MS = 1400

/** Placeholder old-text glide: 300ms delay + 480ms. */
internal const val DIRECT_PLACEHOLDER_EXIT_DELAY_MS = 300
internal const val DIRECT_PLACEHOLDER_EXIT_MS = 480

/** Placeholder new-text glide: 460ms delay + 600ms. */
internal const val DIRECT_PLACEHOLDER_ENTER_DELAY_MS = 460
internal const val DIRECT_PLACEHOLDER_ENTER_MS = 600

/** Send/mic pulse: 900ms delay + 550ms. */
internal const val DIRECT_PULSE_DELAY_MS = 900
internal const val DIRECT_PULSE_MS = 550

/**
 * Emanating ring, exact HTML `.send-pulse-ring`: the ring box sits
 * at `inset: -4px` around the button with a 2px border, so its
 * stroke centre is 3dp outside the button's edge; it animates
 * opacity 0.9 -> 0 and scale 0.95 -> 1.35 over 550ms ease-out at
 * the 900ms delay, border `rgba(96,165,250,0.95)`. Starting
 * outside the button is what makes it visible — a ring drawn at
 * button size starts under the opaque circle and only emerges as
 * it has already faded (Kristin 2026-12-31: pulse seen, no ring).
 */
internal const val DIRECT_RING_OUTSET_DP = 4f
internal const val DIRECT_RING_STROKE_DP = 2f
internal const val DIRECT_RING_START_SCALE = 0.95f
internal const val DIRECT_RING_END_SCALE = 1.35f
internal const val DIRECT_RING_START_OPACITY = 0.9f

/** Ring stroke-centre radius in dp for a button of [buttonSizeDp]. */
internal fun directRingRadiusDp(buttonSizeDp: Float, scale: Float): Float =
    (buttonSizeDp / 2f + DIRECT_RING_OUTSET_DP - DIRECT_RING_STROKE_DP / 2f) * scale

/** Quiet fallback crossfade back to "Relay message". */
internal const val DIRECT_FALLBACK_MS = 200

internal enum class DirectComposerTransition {
    None,
    EnterDirect,
    ExitDirect,
}

/**
 * Pure transition decision, unit-tested: [previous] null means the
 * composer has not composed yet (thread entry), so nothing plays
 * whatever [current] is. Entering direct plays only once the entry
 * hydration grace has passed; leaving direct always gets the quiet
 * fallback.
 */
internal fun directComposerTransition(
    previous: Boolean?,
    current: Boolean,
    millisSinceFirstComposition: Long,
): DirectComposerTransition = when {
    previous == null || previous == current -> DirectComposerTransition.None
    current && millisSinceFirstComposition > DIRECT_COMPOSER_SETTLE_MS ->
        DirectComposerTransition.EnterDirect

    current -> DirectComposerTransition.None
    else -> DirectComposerTransition.ExitDirect
}

/** Animation triggers for one composer; bumped once per transition. */
/**
 * Whether one animation consumer should play [trigger]: only
 * a trigger that advanced AFTER that consumer first composed.
 * The mic and send circles are two separate pulse consumers
 * swapped by draft/attachment state, and the placeholder
 * leaves composition while typing — a fresh consumer whose
 * first composition sees an old trigger must not replay the
 * choreography (Kristin 2027-01-01: the mic ring replayed
 * when the send circle swapped back to mic after staging /
 * sending, long after direct connected). Pure, unit-tested.
 */
internal fun directTriggerShouldPlay(seenTrigger: Int, trigger: Int): Boolean =
    trigger > seenTrigger

internal class DirectComposerAnimationState {
    var enterTrigger by mutableIntStateOf(0)
        private set
    var exitTrigger by mutableIntStateOf(0)
        private set

    internal fun playEnter() {
        enterTrigger++
    }

    internal fun playExit() {
        exitTrigger++
    }
}

/**
 * Remembers the animation state for a composer whose direct-ness is
 * [direct] (encrypted 1:1 AND channel connected). Fires the enter
 * choreography only on a genuine transition into direct while
 * composed — never on recomposition, never on re-entering an
 * already-direct thread.
 */
@Composable
internal fun rememberDirectComposerAnimation(direct: Boolean): DirectComposerAnimationState {
    val state = remember { DirectComposerAnimationState() }
    val firstCompositionNanos = remember { System.nanoTime() }
    var previous by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(direct) {
        val elapsedMs = (System.nanoTime() - firstCompositionNanos) / 1_000_000L
        when (directComposerTransition(previous, direct, elapsedMs)) {
            DirectComposerTransition.EnterDirect -> state.playEnter()
            DirectComposerTransition.ExitDirect -> state.playExit()
            DirectComposerTransition.None -> Unit
        }
        previous = direct
    }
    return state
}

/** The mockup's calm ease-out, shared by sweep, glide and pulse. */
private val DirectEasing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private val GlideEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/** CSS `ease-out`, the ring keyframes' timing function. */
private val RingEasing = CubicBezierEasing(0f, 0f, 0.58f, 1f)

/**
 * Border overlay for the composer pill: ONLY the travelling beam
 * on each enter trigger. Settled direct draws nothing — Kristin
 * 2026-12-31 does not want the mockup's settled blue border around
 * the input once direct, so the pill returns to its normal border
 * when the sweep ends. Drawn inside the pill's own bounds (24dp
 * corners, matching the field) so nothing shifts layout; the beam
 * is a horizontal gradient stroked around the ring, its bright
 * segment crossing left to right over [DIRECT_SWEEP_MS] exactly as
 * the mockup's beam crosses the pill.
 */
@Composable
internal fun DirectComposerBorder(
    state: DirectComposerAnimationState,
    modifier: Modifier = Modifier,
) {
    // Exact HTML glass gradient: rgba(37,99,235,.35) ->
    // #60A5FA -> #93C5FD -> rgba(37,99,235,.35).
    val blue = Color(0xFF2563EB)
    val beamBright = Color(0xFF60A5FA)
    val beamPale = Color(0xFF93C5FD)
    val sweep = remember { Animatable(0f) }
    var sweeping by remember { mutableStateOf(false) }
    var seenEnterTrigger by remember { mutableIntStateOf(state.enterTrigger) }
    LaunchedEffect(state.enterTrigger) {
        if (!directTriggerShouldPlay(seenEnterTrigger, state.enterTrigger)) {
            return@LaunchedEffect
        }
        seenEnterTrigger = state.enterTrigger
        sweeping = true
        sweep.snapTo(0f)
        sweep.animateTo(1f, tween(DIRECT_SWEEP_MS, easing = DirectEasing))
        sweeping = false
    }
    if (!sweeping) return
    Canvas(modifier = modifier) {
        val strokePx = 1.5.dp.toPx()
        val inset = strokePx / 2f
        val corner = CornerRadius(24.dp.toPx())
        if (sweeping) {
            // Beam 65% of the pill wide, travelling from fully left
            // of the pill to past its right edge (mockup keyframes:
            // left -65% -> 96% at 85% -> 112%, fading at the end).
            val beamWidth = size.width * 0.65f
            val beamLeft = -beamWidth + (size.width + beamWidth * 1.2f) * sweep.value
            val fade = if (sweep.value > 0.85f) (1f - sweep.value) / 0.15f else 1f
            val brush = Brush.horizontalGradient(
                colorStops = arrayOf(
                    0f to Color.Transparent,
                    0.25f to blue.copy(alpha = 0.35f * fade),
                    0.55f to beamBright.copy(alpha = fade),
                    0.72f to beamPale.copy(alpha = fade),
                    0.85f to blue.copy(alpha = 0.35f * fade),
                    1f to Color.Transparent,
                ),
                startX = beamLeft,
                endX = beamLeft + beamWidth,
            )
            drawRoundRect(
                brush = brush,
                topLeft = Offset(inset, inset),
                size = Size(size.width - strokePx, size.height - strokePx),
                cornerRadius = corner,
                style = Stroke(strokePx),
            )
        }
    }
}

/**
 * The composer's placeholder with the direct glide: on enter,
 * [encryptedPlaceholder] ("Relay message") slides up 7dp fading out
 * while [directPlaceholder] ("Relay direct") rises 8dp fading in,
 * overlapping; on exit, a quiet 200ms crossfade back. Settled states
 * render exactly one text, in the design-system placeholder colour.
 * Only composed while the draft is empty (the field gates that), so
 * typing hides it instantly as before.
 */
@Composable
internal fun DirectComposerPlaceholder(
    direct: Boolean,
    state: DirectComposerAnimationState,
    encryptedPlaceholder: String,
    directPlaceholder: String,
    plainPlaceholder: String,
    isEncrypted: Boolean,
    textStyle: TextStyle,
) {
    val color = placeholderColor(MaterialTheme.colorScheme)
    val oldAlpha = remember { Animatable(0f) }
    val oldOffset = remember { Animatable(0f) }
    val newAlpha = remember { Animatable(1f) }
    val newOffset = remember { Animatable(0f) }
    var gliding by remember { mutableStateOf(false) }
    var fadingBack by remember { mutableStateOf(false) }
    var seenEnterTrigger by remember { mutableIntStateOf(state.enterTrigger) }
    var seenExitTrigger by remember { mutableIntStateOf(state.exitTrigger) }

    LaunchedEffect(state.enterTrigger) {
        if (!directTriggerShouldPlay(seenEnterTrigger, state.enterTrigger)) {
            return@LaunchedEffect
        }
        seenEnterTrigger = state.enterTrigger
        gliding = true
        fadingBack = false
        oldAlpha.snapTo(1f)
        oldOffset.snapTo(0f)
        newAlpha.snapTo(0f)
        newOffset.snapTo(8f)
        launch {
            delay(DIRECT_PLACEHOLDER_EXIT_DELAY_MS.toLong())
            launch {
                oldAlpha.animateTo(
                    0f,
                    tween(DIRECT_PLACEHOLDER_EXIT_MS, easing = GlideEasing),
                )
            }
            oldOffset.animateTo(
                -7f,
                tween(DIRECT_PLACEHOLDER_EXIT_MS, easing = GlideEasing),
            )
        }
        launch {
            delay(DIRECT_PLACEHOLDER_ENTER_DELAY_MS.toLong())
            launch {
                newAlpha.animateTo(
                    1f,
                    tween(DIRECT_PLACEHOLDER_ENTER_MS, easing = GlideEasing),
                )
            }
            newOffset.animateTo(
                0f,
                tween(DIRECT_PLACEHOLDER_ENTER_MS, easing = GlideEasing),
            )
        }
        delay(
            (DIRECT_PLACEHOLDER_ENTER_DELAY_MS + DIRECT_PLACEHOLDER_ENTER_MS).toLong(),
        )
        gliding = false
    }
    LaunchedEffect(state.exitTrigger) {
        if (!directTriggerShouldPlay(seenExitTrigger, state.exitTrigger)) {
            return@LaunchedEffect
        }
        seenExitTrigger = state.exitTrigger
        gliding = false
        fadingBack = true
        oldAlpha.snapTo(1f)
        oldOffset.snapTo(0f)
        newAlpha.snapTo(0f)
        newOffset.snapTo(0f)
        launch {
            oldAlpha.animateTo(0f, tween(DIRECT_FALLBACK_MS))
        }
        newAlpha.animateTo(1f, tween(DIRECT_FALLBACK_MS))
        fadingBack = false
    }

    Box {
        when {
            gliding -> {
                Text(
                    text = encryptedPlaceholder,
                    style = textStyle,
                    color = color,
                    maxLines = 1,
                    modifier = Modifier
                        .offset(y = oldOffset.value.dp)
                        .alpha(oldAlpha.value),
                )
                Text(
                    text = directPlaceholder,
                    style = textStyle,
                    color = color,
                    maxLines = 1,
                    modifier = Modifier
                        .offset(y = newOffset.value.dp)
                        .alpha(newAlpha.value),
                )
            }

            fadingBack -> {
                Text(
                    text = directPlaceholder,
                    style = textStyle,
                    color = color,
                    maxLines = 1,
                    modifier = Modifier.alpha(oldAlpha.value),
                )
                Text(
                    text = encryptedPlaceholder,
                    style = textStyle,
                    color = color,
                    maxLines = 1,
                    modifier = Modifier.alpha(newAlpha.value),
                )
            }

            else -> Text(
                text = when {
                    direct -> directPlaceholder
                    isEncrypted -> encryptedPlaceholder
                    else -> plainPlaceholder
                },
                style = textStyle,
                color = color,
                maxLines = 1,
            )
        }
    }
}

/**
 * Wraps the send/mic circle for the pulse handoff: 900ms after the
 * enter trigger the circle scales to 1.07 and back over 550ms while
 * the HTML ring emanates from 4dp outside it — scale 0.95 -> 1.35,
 * opacity 0.9 -> 0, 550ms ease-out, 2dp border
 * `rgba(96,165,250,0.95)` (the CSS transform scales the border
 * width too). Drawn behind the button with no layout size of its
 * own, so nothing shifts; the wrapped button keeps its own press
 * scale and gestures untouched.
 */
@Composable
internal fun DirectComposerPulse(
    state: DirectComposerAnimationState,
    buttonSize: Dp,
    content: @Composable () -> Unit,
) {
    val ringColor = Color(0xFF60A5FA)
    val scale = remember { Animatable(1f) }
    val ringScale = remember { Animatable(DIRECT_RING_START_SCALE) }
    val ringAlpha = remember { Animatable(0f) }
    var seenEnterTrigger by remember { mutableIntStateOf(state.enterTrigger) }
    LaunchedEffect(state.enterTrigger) {
        if (!directTriggerShouldPlay(seenEnterTrigger, state.enterTrigger)) {
            return@LaunchedEffect
        }
        seenEnterTrigger = state.enterTrigger
        delay(DIRECT_PULSE_DELAY_MS.toLong())
        ringAlpha.snapTo(DIRECT_RING_START_OPACITY)
        ringScale.snapTo(DIRECT_RING_START_SCALE)
        launch {
            ringAlpha.animateTo(0f, tween(DIRECT_PULSE_MS, easing = RingEasing))
        }
        launch {
            ringScale.animateTo(
                DIRECT_RING_END_SCALE,
                tween(DIRECT_PULSE_MS, easing = RingEasing),
            )
        }
        scale.animateTo(1.07f, tween(DIRECT_PULSE_MS * 2 / 5, easing = GlideEasing))
        scale.animateTo(1f, tween(DIRECT_PULSE_MS * 3 / 5, easing = GlideEasing))
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.drawBehind {
            if (ringAlpha.value > 0f) {
                drawCircle(
                    color = ringColor.copy(alpha = 0.95f * ringAlpha.value),
                    radius = directRingRadiusDp(buttonSize.value, ringScale.value).dp.toPx(),
                    style = Stroke((DIRECT_RING_STROKE_DP * ringScale.value).dp.toPx()),
                )
            }
        },
    ) {
        Box(modifier = Modifier.scale(scale.value)) {
            content()
        }
    }
}
