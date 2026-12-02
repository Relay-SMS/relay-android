/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.relay.sms.ui.theme.ConversationBackground
import java.io.File
import kotlin.math.roundToInt

/**
 * Round 72 — the floating bars' glass: the frosted blur + fading
 * scrim drawn BEHIND the thread header (top) and the composer
 * (bottom), over the thread's full-screen background. The bars
 * themselves paint no surface any more — they float over the
 * background, and this layer is what keeps their text readable
 * while letting the background show through.
 *
 * Two layers, both holding full strength through the bar and
 * feathering out at the bar's CONTENT-FACING edge (the header's
 * bottom, the composer's top) — the glass dissolves into the
 * scrolling list over [GLASS_FEATHER_DP] instead of cutting off
 * with a hard line, like a drop shadow's falloff:
 *
 *   - the blur (API 31+ only, [BlurEffect] needs it): a second
 *     copy of the background image, drawn at window size and
 *     offset so it lines up exactly with the full-screen
 *     background behind the list, then blurred. It is clipped
 *     to the bar, so only the bar's strip of the image is
 *     frosted — the list itself is never blurred, for
 *     performance. The copy carries the same dimming overlay
 *     as the full-screen image, so its brightness matches.
 *     Below API 31 there is no blur at all (the copy is not
 *     drawn — an unblurred copy would be a sharp, misaligned
 *     duplicate); the scrim below is the whole effect there.
 *     The blur is masked with a vertical alpha gradient
 *     ([BlendMode.DstIn] in an offscreen layer) so it ramps to
 *     transparent over the feather at the content-facing edge —
 *     without the mask the blurred copy would end in a sharp
 *     line exactly where the bar meets the list.
 *   - the scrim (every API level): a vertical gradient of the
 *     veil colour — full strength from the bar's OUTER edge
 *     (the very top for the header, the very bottom for the
 *     composer) through the bar, then fading to transparent
 *     over the feather at the inner edge, where the bar meets
 *     the thread. Bubbles scrolling up to the bar fade out
 *     under the veil instead of meeting a hard edge, and the
 *     title / composer text sits under the full veil, so it
 *     stays readable over a busy photo.
 *
 * The veil colour follows the background, so the scrim is
 * invisible where there is nothing to veil (see
 * [glassVeilColor]): over the plain theme background it IS the
 * theme background, over a solid colour it IS that colour, and
 * only over an image is it a black (dark theme) / white (light
 * theme) veil — the same dimming language the image overlay
 * already uses. A solid colour or the default background never
 * needs a blur either: there is nothing to frost.
 *
 * The pill and the send/mic circle keep their own solid
 * backgrounds (see `ComposerBar` / `NoteComposerBar`) — this
 * layer only veils the area AROUND them. The bar's CONTENT
 * (text, icons, input) is drawn ABOVE this layer, so the
 * feather never dims it — only the glass fades.
 *
 * Callers: pass `Modifier.matchParentSize()` as the [modifier]
 * — the bar is a wrap-content `Box`, and `fillMaxSize()` there
 * would force the bar to full screen height (the glass would
 * size the Box instead of matching it).
 *
 * The scrim uses the spread operator below: the `vararg`
 * [Brush.verticalGradient] overload is the only one that takes
 * custom stop fractions (the `List<Color>` overload spaces
 * stops evenly, which would move the feather stops), and the
 * spread copies a 4-element array once per bar composition —
 * a negligible cost.
 */
@Suppress("SpreadOperator")
@Composable
fun GlassBarBackground(
    background: ConversationBackground? = null,
    imageFile: File? = null,
    edge: GlassBarEdge,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.background.luminance() < 0.5f
    // An image counts only when its file is really there: a
    // deleted file renders as the default background (see
    // [ThreadBackground]), so a black/white veil over the theme
    // background would be a visible tint for nothing.
    val hasImage = background?.hasImage == true && imageFile != null && imageFile.exists()
    val veilColor = glassVeilColor(background, hasImage, isDark, cs.background)
    val blurAvailable = hasImage && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    // The veil strength follows what is under it: over the frosted
    // blur it stays light so the frost actually shows (the old
    // 0.7 veil buried it under a dark band); over a sharp image
    // (no blur below API 31) it is stronger for readability; over
    // a flat background the veil IS that colour, so a strong peak
    // only veils the bubbles scrolling under the bar.
    val peakAlpha = when {
        blurAvailable -> GLASS_SCRIM_PEAK_ALPHA
        hasImage -> GLASS_IMAGE_NO_BLUR_PEAK_ALPHA
        else -> GLASS_FLAT_PEAK_ALPHA
    }
    // The feather is an absolute distance ([GLASS_FEATHER_DP])
    // extending PAST the bar's inner edge into the list: the
    // glass layer is taller than the bar by the feather, offset
    // so the extra strip lies over the scrolling content, and
    // clipped to that extended layer. The bar's measured height
    // is unchanged (the layer overflows its parent), the bar's
    // content is drawn above it and never fades, and the layer
    // carries no pointer handlers, so touches pass through to
    // the list underneath.
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val barHeightPx = with(density) { maxHeight.toPx() }
        val featherPx = with(density) { GLASS_FEATHER_DP.dp.toPx() }
        val extendedHeightPx = barHeightPx + featherPx
        val featherFraction = if (extendedHeightPx > 0f) {
            (featherPx / extendedHeightPx).coerceIn(0f, 0.5f)
        } else {
            0.15f
        }
        val stops = glassScrimStops(edge, featherFraction, peakAlpha)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .requiredHeight(maxHeight + GLASS_FEATHER_DP.dp)
                .offset(
                    y = if (edge == GlassBarEdge.TOP) 0.dp else (-GLASS_FEATHER_DP).dp,
                )
                .clipToBounds(),
        ) {
            // `hasImage` already proved both non-null, but the
            // smart cast does not survive the boolean — re-check
            // the locals instead of forcing with `!!`.
            if (blurAvailable) {
                val file = imageFile
                val bg = background
                if (file != null && bg != null) {
                    FeatheredBlur(
                        edge = edge,
                        featherFraction = featherFraction,
                    ) {
                        BlurredBackgroundCopy(imageFile = file, background = bg, isDark = isDark)
                    }
                }
            }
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
 * Round 73 — the feather for the blurred copy: the frosted layer
 * ramps to transparent over [GLASS_FEATHER_DP] at the bar's
 * content-facing edge (the header's bottom, the composer's top),
 * so the blur dissolves into the scrolling list instead of
 * ending in a sharp line. The mask is a [BlendMode.DstIn]
 * vertical gradient drawn over the content in an offscreen
 * layer — the offscreen layer is load-bearing: without it the
 * [BlendMode.DstIn] would composite against the whole window
 * and erase the list behind the bar, not just the blur.
 * The scrim (see [GlassBarBackground]) feathers the same way
 * with its own gradient stops; the two falloffs share the
 * [featherFraction] so the blur and the veil end together.
 */
@Composable
private fun FeatheredBlur(
    edge: GlassBarEdge,
    featherFraction: Float,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                val mask = when (edge) {
                    GlassBarEdge.TOP -> Brush.verticalGradient(
                        0f to Color.Black,
                        (1f - featherFraction) to Color.Black,
                        1f to Color.Transparent,
                    )

                    GlassBarEdge.BOTTOM -> Brush.verticalGradient(
                        0f to Color.Transparent,
                        featherFraction to Color.Black,
                        1f to Color.Black,
                    )
                }
                drawRect(brush = mask, blendMode = BlendMode.DstIn)
            },
    ) {
        content()
    }
}

/**
 * The blurred copy of the background image, aligned with the
 * full-screen background: drawn at window size inside the bar
 * and shifted up by the bar's own window Y, so the strip it
 * shows is the same strip the background shows behind the bar.
 * The outer box clips it to the bar. The bar moves with the
 * keyboard (`imePadding`), so its window Y is re-read on every
 * move and the copy tracks it.
 */
@Composable
private fun BlurredBackgroundCopy(
    imageFile: File,
    background: ConversationBackground,
    isDark: Boolean,
) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val blurRadiusPx = with(density) { GLASS_BLUR_RADIUS_DP.dp.toPx() }
    // Built once per radius, only ever on API 31+ (the caller
    // guards the whole copy): constructing a [BlurEffect] below
    // API 31 would hand the framework an effect it cannot run.
    val blurEffect = remember(blurRadiusPx) { BlurEffect(blurRadiusPx, blurRadiusPx) }
    var barTopYPx by remember { mutableFloatStateOf(0f) }
    val overlayAlpha = background.overlayAlpha(isDark)
    val overlayColor = background.overlayColor(isDark)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates -> barTopYPx = coordinates.positionInWindow().y },
    ) {
        Box(
            modifier = Modifier
                .size(configuration.screenWidthDp.dp, configuration.screenHeightDp.dp)
                .offset { IntOffset(0, -barTopYPx.roundToInt()) },
        ) {
            AsyncImage(
                model = imageFile,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { renderEffect = blurEffect },
            )
            if (overlayAlpha != null && overlayColor != null && overlayAlpha > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(overlayColor.copy(alpha = overlayAlpha)),
                )
            }
        }
    }
}

/**
 * The scrim's veil colour: invisible over a flat background
 * (the theme background, or the solid colour itself), a
 * black/white veil only over an image. `hasImage` is the
 * caller's file-exists-checked flag, not just
 * [ConversationBackground.hasImage]: a missing file must veil
 * as the default background, not as an image.
 */
internal fun glassVeilColor(
    background: ConversationBackground?,
    hasImage: Boolean,
    isDark: Boolean,
    themeBackground: Color,
): Color = when {
    hasImage -> if (isDark) Color.Black else Color.White
    background?.colorArgb != null -> Color(background.colorArgb)
    else -> themeBackground
}

/**
 * The scrim's gradient stops as (fraction, alpha) pairs:
 * full strength from the bar's outer edge through the bar,
 * then a soft falloff to transparent over the feather
 * ([featherFraction] of the bar's height — [GLASS_FEATHER_DP]
 * in absolute terms) at the inner edge, where the bar meets
 * the thread. The mid-stop in the falloff keeps the fade
 * smooth instead of a straight two-stop ramp. The title /
 * composer text sits under the full veil, so it stays readable
 * over a busy photo, while bubbles scrolling up to the bar
 * dissolve under the feather instead of meeting a hard edge.
 *
 * [featherFraction] is the feather as a fraction of the bar's
 * height, clamped to [0, 0.5] by the caller: a very short bar
 * never feathers more than half its height.
 */
internal fun glassScrimStops(
    edge: GlassBarEdge,
    featherFraction: Float,
    peakAlpha: Float = GLASS_SCRIM_PEAK_ALPHA,
): List<Pair<Float, Float>> {
    val f = featherFraction.coerceIn(0f, 0.5f)
    return when (edge) {
        GlassBarEdge.TOP -> listOf(
            0f to peakAlpha,
            (1f - f) to peakAlpha,
            (1f - f / 2f) to peakAlpha * 0.5f,
            1f to 0f,
        )

        GlassBarEdge.BOTTOM -> listOf(
            0f to 0f,
            (f / 2f) to peakAlpha * 0.5f,
            f to peakAlpha,
            1f to peakAlpha,
        )
    }
}

/**
 * The scrim's strongest alpha over the frosted blur (image
 * background, API 31+). The old 0.7 veil buried the frost
 * under a dark band with a hard edge; 0.42 lets the blur show
 * while the blurred copy's own dimming overlay keeps the
 * title / composer text readable over a busy photo. The
 * no-blur and flat-background peaks are stronger (see
 * [GLASS_IMAGE_NO_BLUR_PEAK_ALPHA] / [GLASS_FLAT_PEAK_ALPHA]).
 */
internal const val GLASS_SCRIM_PEAK_ALPHA: Float = 0.42f

/** The scrim peak over a sharp image with no blur (below API 31): stronger, for text readability. */
internal const val GLASS_IMAGE_NO_BLUR_PEAK_ALPHA: Float = 0.58f

/** The scrim peak over a flat background, where the veil is that colour itself. */
internal const val GLASS_FLAT_PEAK_ALPHA: Float = 0.72f

/** The frosted-blur radius over an image background (API 31+ only). */
private const val GLASS_BLUR_RADIUS_DP: Float = 24f

/**
 * The feather at the bar's content-facing edge: the glass
 * (blur + scrim) ramps from full to transparent over this
 * distance, extending past the bar into the scrolling list,
 * like a drop shadow's falloff, so the bar dissolves instead
 * of cutting off with a hard line. The bar's content sits
 * above the glass and is never in the fade.
 */
internal const val GLASS_FEATHER_DP: Float = 56f
