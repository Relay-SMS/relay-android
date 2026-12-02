/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.relay.sms.ui.theme.ConversationBackground
import com.relay.sms.ui.theme.LocalGlassBarsEnabled

/**
 * Round 72 — the floating bars' background: a gradient feather
 * drawn BEHIND the thread header (top) and the composer
 * (bottom), over the thread's full-screen background. The bars
 * themselves paint no surface any more — they float over the
 * background, and this layer is what keeps their text readable
 * while letting the thread content show through.
 *
 * One treatment for every chat (Kristin, 2026-12-02): the same
 * gradient feather at the top AND the bottom whether or not a
 * chat background image is set — no blurred copy of the image,
 * no separate veil-over-image path. The scrim is a vertical
 * gradient of the veil colour — full strength from the bar's
 * OUTER edge (the very top for the header, the very bottom for
 * the composer) through the bar, then fading to transparent
 * over the feather at the inner edge, where the bar meets the
 * thread. Content scrolling under the bar (a photo message, the
 * background image) shows through the gradient, darkened (dark
 * theme) or lightened (light theme) enough that the title /
 * composer text stays readable, and dissolves under the feather
 * instead of meeting a hard edge.
 *
 * The veil colour is the flat background colour (see
 * [glassVeilColor]): the solid chat colour when one is set,
 * else the theme background — including over a background
 * image, so an image chat's bars look exactly like a
 * no-background chat's.
 *
 * The geometry is asymmetric: the header feather is long
 * (100dp into the list), the footer fade is shifted down into
 * the bar so it reaches only 20dp above the composer and never
 * darkens the latest bubble resting above it. The glass-bars
 * switch (Settings -> Appearance, default ON, local-only)
 * turns the gradient off for a solid bar background with no
 * feather.
 *
 * The pill and the send/mic circle keep their own solid
 * backgrounds (see `ComposerBar` / `NoteComposerBar`) — this
 * layer only veils the area AROUND them. The bar's CONTENT
 * (text, icons, input) is drawn ABOVE this layer, so the
 * feather never dims it — only the gradient fades.
 *
 * Callers: pass `Modifier.matchParentSize()` as the [modifier]
 * — the bar is a wrap-content `Box`, and `fillMaxSize()` there
 * would force the bar to full screen height (the gradient would
 * size the Box instead of matching it).
 *
 * The scrim uses the spread operator below: the `vararg`
 * [Brush.verticalGradient] overload is the only one that takes
 * custom stop fractions (the `List<Color>` overload spaces
 * stops evenly, which would move the feather stops), and the
 * spread copies a small array once per bar composition —
 * a negligible cost.
 */
@Suppress("SpreadOperator")
@Composable
fun GlassBarBackground(
    background: ConversationBackground? = null,
    edge: GlassBarEdge,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val veilColor = glassVeilColor(background, cs.background)
    // Glass bars switch (Settings -> Appearance, local-only,
    // default ON): off paints a solid bar background below —
    // no gradient, no feather — over the same geometry.
    val glassEnabled = LocalGlassBarsEnabled.current
    // The feather geometry is asymmetric (see
    // [glassFeatherReachDp] / [glassFeatherFadeDp]): the header
    // feather reaches far into the list for a long, smooth
    // dissolve, while the footer fade is shifted DOWN into the
    // bar so it reaches only a short way above the composer —
    // the latest bubble, resting 24dp above the bar, is never
    // darkened by it. The gradient layer is taller than the bar
    // by the reach, offset so the extra strip lies over the
    // scrolling content, and clipped to that extended layer.
    // The bar's measured height is unchanged (the layer
    // overflows its parent), the bar's content is drawn above
    // it and never fades, and the layer carries no pointer
    // handlers, so touches pass through to the list underneath.
    // The footer layer ALSO extends below the bar by the
    // navigation-bar inset: the composer already carries that
    // inset as padding, but if a parent ever stops the bar
    // short of the screen bottom the gradient (or the solid
    // bar) still runs to the very bottom — no unveiled strip
    // under the message bar. When the bar already reaches the
    // bottom the extra strip simply falls off-screen; when the
    // picker is open below the composer the picker, drawn
    // after, paints over it.
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val navBottomDp = if (edge == GlassBarEdge.BOTTOM) {
            with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
        } else {
            0.dp
        }
        if (!glassEnabled) {
            // Solid bar: the veil colour at full strength,
            // exactly the bar's height plus the footer
            // extension above. No feather strip into the list.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .requiredHeight(maxHeight + navBottomDp)
                    .background(veilColor),
            )
            return@BoxWithConstraints
        }
        val reachDp = glassFeatherReachDp(edge)
        val fadeDp = glassFeatherFadeDp(edge)
        val extendedHeightDp = maxHeight + reachDp.dp + navBottomDp
        val extendedHeightPx = with(density) { extendedHeightDp.toPx() }
        val fadePx = with(density) { fadeDp.dp.toPx() }
        // The fade zone as fractions of the extended layer. No
        // 0.5 clamp: the header feather is longer than half the
        // extended layer on a short header (100dp of feather
        // under an ~88dp header), and clamping it would shorten
        // the dissolve back to the old hard-ish edge. The
        // fractions only need to stay inside [0, 1] and ordered.
        val fadeStartFraction: Float
        val fadeEndFraction: Float
        if (extendedHeightPx > 0f) {
            when (edge) {
                GlassBarEdge.TOP -> {
                    fadeStartFraction =
                        ((extendedHeightPx - fadePx) / extendedHeightPx).coerceIn(0f, 1f)
                    fadeEndFraction = 1f
                }

                GlassBarEdge.BOTTOM -> {
                    fadeStartFraction = 0f
                    fadeEndFraction = (fadePx / extendedHeightPx).coerceIn(0f, 1f)
                }
            }
        } else {
            fadeStartFraction = 0f
            fadeEndFraction = 1f
        }
        val stops = glassScrimStops(edge, fadeStartFraction, fadeEndFraction)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .requiredHeight(extendedHeightDp)
                .offset(
                    y = if (edge == GlassBarEdge.TOP) 0.dp else (-reachDp).dp,
                )
                .clipToBounds(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            *stops.map { (fraction, alpha) ->
                                fraction to veilColor.copy(alpha = alpha)
                            }.toTypedArray(),
                        ),
                    ),
            )
        }
    }
}

/**
 * The bars' veil colour, for the gradient and the solid bar
 * alike: the solid chat colour when one is set, else the theme
 * background. A background image veils with the theme
 * background too — the same treatment as no background at all
 * (Kristin, 2026-12-02), so the header/composer text keeps its
 * usual contrast while the image shows through the feather.
 */
internal fun glassVeilColor(
    background: ConversationBackground?,
    themeBackground: Color,
): Color = when {
    background?.colorArgb != null -> Color(background.colorArgb)
    else -> themeBackground
}

/**
 * The scrim's gradient stops as (fraction, alpha) pairs over
 * the extended gradient layer: full strength from the bar's
 * outer edge through the bar, then a multi-stop smoothstep
 * falloff to transparent across the fade zone
 * ([fadeStartFraction]..[fadeEndFraction] of the extended
 * layer), where the bar meets the thread. The intermediate
 * stops keep the long header feather dissolving smoothly
 * instead of ramping in a straight line. The title / composer
 * text sits under the full veil (the footer's fade ends
 * inside the bar, below the pill), so it stays readable over
 * whatever shows through, while bubbles scrolling up to the
 * bar dissolve under the feather instead of meeting a hard
 * edge.
 *
 * The fractions are NOT clamped to half the layer: the header
 * feather (100dp) is longer than half the extended layer, so
 * its fade legitimately starts before the midpoint. They are
 * only kept inside [0, 1] and ordered.
 */
internal fun glassScrimStops(
    edge: GlassBarEdge,
    fadeStartFraction: Float,
    fadeEndFraction: Float,
    peakAlpha: Float = GLASS_SCRIM_PEAK_ALPHA,
): List<Pair<Float, Float>> {
    val start = fadeStartFraction.coerceIn(0f, 1f)
    val end = fadeEndFraction.coerceIn(start, 1f)
    // Smoothstep (3t^2 - 2t^3) at quarter steps: the alpha
    // eases out of the hold and into transparent, so neither
    // end of the fade shows a kink.
    val steps = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
    fun smooth(t: Float): Float = t * t * (3f - 2f * t)
    val fadeStops = steps.map { t ->
        val fraction = start + t * (end - start)
        val factor = when (edge) {
            GlassBarEdge.TOP -> 1f - smooth(t)
            GlassBarEdge.BOTTOM -> smooth(t)
        }
        fraction to peakAlpha * factor
    }
    return when (edge) {
        // Hold full strength from the very top to the fade.
        GlassBarEdge.TOP ->
            if (start > 0f) listOf(0f to peakAlpha) + fadeStops else fadeStops

        // Hold full strength from the fade to the very bottom.
        GlassBarEdge.BOTTOM ->
            if (end < 1f) fadeStops + (1f to peakAlpha) else fadeStops
    }
}

/**
 * The scrim's strongest alpha — the one peak for every chat,
 * with or without a background image. The veil colour IS the
 * flat background colour, so 0.72 keeps the bar text readable
 * over whatever shows through (a photo message, the background
 * image) while still letting that content show.
 */
internal const val GLASS_SCRIM_PEAK_ALPHA: Float = 0.72f

/**
 * How far the gradient layer reaches PAST the bar's inner edge
 * into the scrolling list. The header reaches far
 * ([GLASS_HEADER_FEATHER_DP]) for a long dissolve over the
 * messages; the footer reaches only
 * [GLASS_FOOTER_FEATHER_REACH_DP] above the composer, so the
 * latest bubble — resting 24dp above the bar — sits clear of
 * the fade and is never darkened by it.
 */
internal fun glassFeatherReachDp(edge: GlassBarEdge): Float = when (edge) {
    GlassBarEdge.TOP -> GLASS_HEADER_FEATHER_DP
    GlassBarEdge.BOTTOM -> GLASS_FOOTER_FEATHER_REACH_DP
}

/**
 * The total distance over which the gradient ramps between full
 * and transparent. The header's fade is its whole reach; the
 * footer's fade is longer than its reach — shifted down into
 * the bar ([GLASS_FOOTER_FEATHER_DP] total, only the first
 * [GLASS_FOOTER_FEATHER_REACH_DP] above the composer) — so the
 * footer still dissolves smoothly instead of cutting off over
 * a short strip, and full strength is reached inside the bar,
 * under the composer pill.
 */
internal fun glassFeatherFadeDp(edge: GlassBarEdge): Float = when (edge) {
    GlassBarEdge.TOP -> GLASS_HEADER_FEATHER_DP
    GlassBarEdge.BOTTOM -> GLASS_FOOTER_FEATHER_DP
}

/** The header feather: a long, smooth dissolve into the list. */
internal const val GLASS_HEADER_FEATHER_DP: Float = 100f

/** The footer feather's reach above the composer bar (the bubble rests 24dp above it). */
internal const val GLASS_FOOTER_FEATHER_REACH_DP: Float = 20f

/** The footer feather's total fade, shifted down into the bar. */
internal const val GLASS_FOOTER_FEATHER_DP: Float = 56f
