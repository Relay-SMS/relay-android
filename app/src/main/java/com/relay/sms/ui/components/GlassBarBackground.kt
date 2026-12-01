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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
 * Two layers, both fading toward the middle of the thread:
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
 *   - the scrim (every API level): a vertical gradient of the
 *     veil colour — strongest at the bar's OUTER edge (the very
 *     top for the header, the very bottom for the composer) and
 *     fading to transparent at the INNER edge, where the bar
 *     meets the thread. Bubbles scrolling up to the bar fade
 *     out under the veil instead of meeting a hard edge.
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
 * layer only veils the area AROUND them.
 *
 * Callers: pass `Modifier.matchParentSize()` as the [modifier]
 * — the bar is a wrap-content `Box`, and `fillMaxSize()` there
 * would force the bar to full screen height (the glass would
 * size the Box instead of matching it).
 *
 * The scrim uses the spread operator below: the `vararg`
 * [Brush.verticalGradient] overload is the only one that takes
 * custom stop fractions (the `List<Color>` overload spaces
 * stops evenly, which would move the 0.55/0.45 mid-stop to
 * 0.5), and the spread copies a 3-element array once per bar
 * composition — a negligible cost.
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
    val stops = glassScrimStops(edge)
    Box(modifier = modifier.clipToBounds()) {
        // `hasImage` already proved both non-null, but the
        // smart cast does not survive the boolean — re-check
        // the locals instead of forcing with `!!`.
        if (hasImage && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val file = imageFile
            val bg = background
            if (file != null && bg != null) {
                BlurredBackgroundCopy(imageFile = file, background = bg, isDark = isDark)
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
 * strongest at the bar's outer edge, transparent at the inner
 * edge where the bar meets the thread. The middle stop keeps
 * the fade smooth instead of a straight two-stop ramp.
 */
internal fun glassScrimStops(edge: GlassBarEdge): List<Pair<Float, Float>> = when (edge) {
    GlassBarEdge.TOP -> listOf(
        0f to GLASS_SCRIM_PEAK_ALPHA,
        0.55f to GLASS_SCRIM_PEAK_ALPHA * 0.5f,
        1f to 0f,
    )

    GlassBarEdge.BOTTOM -> listOf(
        0f to 0f,
        0.45f to GLASS_SCRIM_PEAK_ALPHA * 0.5f,
        1f to GLASS_SCRIM_PEAK_ALPHA,
    )
}

/** The scrim's strongest alpha, at the bar's outer edge (over an image background). */
internal const val GLASS_SCRIM_PEAK_ALPHA: Float = 0.55f

/** The frosted-blur radius over an image background (API 31+ only). */
private const val GLASS_BLUR_RADIUS_DP: Float = 16f
