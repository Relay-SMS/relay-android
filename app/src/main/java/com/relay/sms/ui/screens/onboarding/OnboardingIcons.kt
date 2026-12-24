/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.onboarding

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser

/**
 * Kristin's onboarding illustrations, drawn from her exact SVG paths.
 * Light fills from the 2026-12-23 SVGs; dark fills from her dark SVGs
 * (check-dark, chat-dark, relay-pro-dark, no-internet-dark,
 * 2026-12-24): #2A2A2A bodies, #383838 screens, #666666 outlines,
 * #93C5FD accents. Light outline strokes match the thinner dark
 * border (4 units; check 5.5) per Kristin 2026-12-24.
 */
private data class IconPath(
    val data: String,
    val fill: Fill,
    val strokeWidth: Float = 0f,
    val roundCaps: Boolean = false,
    // Accent strokes (check, Wi-Fi, exclamation): #3B82F6 light,
    // #93C5FD dark. Outline strokes use the palette icon stroke.
    val accentStroke: Boolean = false,
    // Dark-SVG fill when it differs from the light fill, its opacity
    // (trial grey lines are #666666 at 0.45), and a dark-only outline
    // color (check circle #6B7280 vs the usual #666666).
    val darkFill: Fill? = null,
    val darkAlpha: Float = 1f,
    val darkStrokeFill: Fill? = null,
)

private enum class Fill {
    PALE, SCREEN, GREY, ACCENT, WHITE, ICE, STROKE, NONE,
    DARK_BG, DARK_CARD, DARK_INNER, DARK_GREY73, DARK_GREY4E, DARK_GREY66,
    DARK_CHECK_STROKE,
}

private val defaultAppPaths = listOf(
    IconPath(
        "M60 106C85.4051 106 106 85.4051 106 60C106 34.5949 85.4051 14 60 14" +
            "C34.5949 14 14 34.5949 14 60C14 85.4051 34.5949 106 60 106Z",
        Fill.PALE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
        darkStrokeFill = Fill.DARK_CHECK_STROKE,
    ),
    IconPath(
        "M60 96C79.8823 96 96 79.8823 96 60C96 40.1177 79.8823 24 60 24" +
            "C40.1177 24 24 40.1177 24 60C24 79.8823 40.1177 96 60 96Z",
        Fill.SCREEN,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath("M44 61L55 72L77 49", Fill.NONE, strokeWidth = 5.5f, roundCaps = true, accentStroke = true),
)

private val importPaths = listOf(
    IconPath(
        "M36 22H106C110.243 22 114.313 23.6857 117.314 26.6863C120.314 29.6869 122 33.7565 122 38V68" +
            "C122 72.2435 120.314 76.3131 117.314 79.3137C114.313 82.3143 110.243 84 106 84H24" +
            "C22.9391 84 21.9217 83.5786 21.1716 82.8284C20.4214 82.0783 20 81.0609 20 80V38" +
            "C20 33.7565 21.6857 29.6869 24.6863 26.6863C27.6869 23.6857 31.7565 22 36 22Z",
        Fill.PALE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath(
        "M82.5 38H37.5C35.567 38 34 39.567 34 41.5C34 43.433 35.567 45 37.5 45H82.5" +
            "C84.433 45 86 43.433 86 41.5C86 39.567 84.433 38 82.5 38Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY73,
    ),
    IconPath(
        "M68.5 53H37.5C35.567 53 34 54.567 34 56.5C34 58.433 35.567 60 37.5 60H68.5" +
            "C70.433 60 72 58.433 72 56.5C72 54.567 70.433 53 68.5 53Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY73,
    ),
    IconPath(
        "M80 54H144C148.243 54 152.313 55.6857 155.314 58.6863C158.314 61.6869 160 65.7565 160 70V112" +
            "C160 113.061 159.579 114.078 158.828 114.828C158.078 115.579 157.061 116 156 116H80" +
            "C75.7565 116 71.6869 114.314 68.6863 111.314C65.6857 108.313 64 104.243 64 100V70" +
            "C64 65.7565 65.6857 61.6869 68.6863 58.6863C71.6869 55.6857 75.7565 54 80 54Z",
        Fill.WHITE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
    ),
    IconPath(
        "M82 64H142C144.122 64 146.157 64.8429 147.657 66.3431C149.157 67.8434 150 69.8783 150 72V106" +
            "C150 106.53 149.789 107.039 149.414 107.414C149.039 107.789 148.53 108 148 108H82" +
            "C79.8783 108 77.8434 107.157 76.3431 105.657C74.8429 104.157 74 102.122 74 100V72" +
            "C74 69.8783 74.8429 67.8434 76.3431 66.3431C77.8434 64.8429 79.8783 64 82 64Z",
        Fill.SCREEN,
        darkFill = Fill.DARK_INNER,
    ),
    IconPath(
        "M126.5 75H89.5C87.567 75 86 76.567 86 78.5C86 80.433 87.567 82 89.5 82H126.5" +
            "C128.433 82 130 80.433 130 78.5C130 76.567 128.433 75 126.5 75Z",
        Fill.ACCENT,
    ),
    IconPath(
        "M112.5 88H89.5C87.567 88 86 89.567 86 91.5C86 93.433 87.567 95 89.5 95H112.5" +
            "C114.433 95 116 93.433 116 91.5C116 89.567 114.433 88 112.5 88Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY4E,
    ),
)

private val trialPaths = listOf(
    IconPath(
        "M138.25 17.5H22.75C19.8505 17.5 17.5 19.8505 17.5 22.75V92.75" +
            "C17.5 95.6495 19.8505 98 22.75 98H138.25C141.149 98 143.5 95.6495 143.5 92.75V22.75" +
            "C143.5 19.8505 141.149 17.5 138.25 17.5Z",
        Fill.PALE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
    ),
    IconPath(
        "M133 26.25H28C27.0335 26.25 26.25 27.0335 26.25 28V77C26.25 77.9665 27.0335 78.75 28 78.75H133" +
            "C133.966 78.75 134.75 77.9665 134.75 77V28C134.75 27.0335 133.966 26.25 133 26.25Z",
        Fill.SCREEN,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath(
        "M70 33.25H35C34.0335 33.25 33.25 34.0335 33.25 35V40.25" +
            "C33.25 41.2165 34.0335 42 35 42H70C70.9665 42 71.75 41.2165 71.75 40.25V35" +
            "C71.75 34.0335 70.9665 33.25 70 33.25Z",
        Fill.ACCENT,
    ),
    IconPath(
        "M126 47.25H35C34.0335 47.25 33.25 48.0335 33.25 49V50.75" +
            "C33.25 51.7165 34.0335 52.5 35 52.5H126C126.966 52.5 127.75 51.7165 127.75 50.75V49" +
            "C127.75 48.0335 126.966 47.25 126 47.25Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY66,
        darkAlpha = 0.45f,
    ),
    IconPath(
        "M105 56.875H35C34.0335 56.875 33.25 57.6585 33.25 58.625V60.375" +
            "C33.25 61.3415 34.0335 62.125 35 62.125H105C105.966 62.125 106.75 61.3415 106.75 60.375V58.625" +
            "C106.75 57.6585 105.966 56.875 105 56.875Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY66,
        darkAlpha = 0.45f,
    ),
    IconPath("M80.5 98V113.75M59.5 113.75H101.5", Fill.NONE, strokeWidth = 4f, roundCaps = true),
    IconPath(
        "M171.5 49H138.25C134.384 49 131.25 52.134 131.25 56V115.5" +
            "C131.25 119.366 134.384 122.5 138.25 122.5H171.5C175.366 122.5 178.5 119.366 178.5 115.5V56" +
            "C178.5 52.134 175.366 49 171.5 49Z",
        Fill.WHITE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
    ),
    IconPath(
        "M169.75 59.5H140C139.034 59.5 138.25 60.2835 138.25 61.25V106.75" +
            "C138.25 107.716 139.034 108.5 140 108.5H169.75C170.716 108.5 171.5 107.716 171.5 106.75V61.25" +
            "C171.5 60.2835 170.716 59.5 169.75 59.5Z",
        Fill.SCREEN,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath(
        "M165.375 64.75H144.375C143.409 64.75 142.625 65.5335 142.625 66.5V70" +
            "C142.625 70.9665 143.409 71.75 144.375 71.75H165.375C166.341 71.75 167.125 70.9665 167.125 70V66.5" +
            "C167.125 65.5335 166.341 64.75 165.375 64.75Z",
        Fill.ACCENT,
    ),
    IconPath(
        "M165.375 77H144.375C143.409 77 142.625 77.7835 142.625 78.75V79.625" +
            "C142.625 80.5915 143.409 81.375 144.375 81.375H165.375C166.341 81.375 167.125 80.5915 167.125 79.625V78.75" +
            "C167.125 77.7835 166.341 77 165.375 77Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY66,
        darkAlpha = 0.45f,
    ),
    IconPath(
        "M158.375 85.75H144.375C143.409 85.75 142.625 86.5335 142.625 87.5V88.375" +
            "C142.625 89.3415 143.409 90.125 144.375 90.125H158.375C159.341 90.125 160.125 89.3415 160.125 88.375V87.5" +
            "C160.125 86.5335 159.341 85.75 158.375 85.75Z",
        Fill.GREY,
        darkFill = Fill.DARK_GREY66,
        darkAlpha = 0.45f,
    ),
    IconPath("M148.75 54.25H161", Fill.NONE, strokeWidth = 3f, roundCaps = true),
    IconPath(
        "M154.875 117.688C156.083 117.688 157.062 116.708 157.062 115.5" +
            "C157.062 114.292 156.083 113.312 154.875 113.312C153.667 113.312 152.688 114.292 152.688 115.5" +
            "C152.688 116.708 153.667 117.688 154.875 117.688Z",
        Fill.STROKE,
    ),
)

@Composable
internal fun OnboardingDefaultAppIcon(modifier: Modifier = Modifier) =
    OnboardingIllustration(defaultAppPaths, Size(120f, 120f), modifier)

@Composable
internal fun OnboardingImportIcon(modifier: Modifier = Modifier) =
    OnboardingIllustration(importPaths, Size(145f, 99f), modifier, Offset(17.5f, 19.5f))

/** Kristin's no-net.svg (220x150): monitor + phone, crossed Wi-Fi. */
private val noNetPaths = listOf(
    IconPath("M88 106V122M62 122H114", Fill.NONE, strokeWidth = 4f, roundCaps = true),
    IconPath(
        "M32 18H144A10 10 0 0 1 154 28V96A10 10 0 0 1 144 106H32" +
            "A10 10 0 0 1 22 96V28A10 10 0 0 1 32 18Z",
        Fill.WHITE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
    ),
    IconPath(
        "M38 29H138A5 5 0 0 1 143 34V90A5 5 0 0 1 138 95H38" +
            "A5 5 0 0 1 33 90V34A5 5 0 0 1 38 29Z",
        Fill.ICE,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath("M62 56C76.5 43.5 99.5 43.5 114 56", Fill.NONE, strokeWidth = 4.5f, roundCaps = true, accentStroke = true),
    IconPath("M71.5 66C80.5 58 95.5 58 104.5 66", Fill.NONE, strokeWidth = 4.5f, roundCaps = true, accentStroke = true),
    IconPath(
        "M88 73.2C89.55 73.2 90.8 74.45 90.8 76C90.8 77.55 89.55 78.8 88 78.8" +
            "C86.45 78.8 85.2 77.55 85.2 76C85.2 74.45 86.45 73.2 88 73.2Z",
        Fill.ACCENT,
    ),
    IconPath("M69 45L107 81", Fill.ICE, strokeWidth = 9f, roundCaps = true, darkFill = Fill.DARK_CARD),
    IconPath("M69 45L107 81", Fill.NONE, strokeWidth = 4.5f, roundCaps = true, accentStroke = true),
    IconPath(
        "M152 54H186A10 10 0 0 1 196 64V126A10 10 0 0 1 186 136H152" +
            "A10 10 0 0 1 142 126V64A10 10 0 0 1 152 54Z",
        Fill.WHITE,
        strokeWidth = 4f,
        darkFill = Fill.DARK_BG,
    ),
    IconPath(
        "M155 65H183A4 4 0 0 1 187 69V115A4 4 0 0 1 183 119H155" +
            "A4 4 0 0 1 151 115V69A4 4 0 0 1 155 65Z",
        Fill.ICE,
        darkFill = Fill.DARK_CARD,
    ),
    IconPath("M163 59.5H175", Fill.NONE, strokeWidth = 3f, roundCaps = true),
    IconPath(
        "M169 124.2C170.55 124.2 171.8 125.45 171.8 127C171.8 128.55 170.55 129.8 169 129.8" +
            "C167.45 129.8 166.2 128.55 166.2 127C166.2 125.45 167.45 124.2 169 124.2Z",
        Fill.STROKE,
    ),
    IconPath("M169 77V96", Fill.NONE, strokeWidth = 5.5f, roundCaps = true, accentStroke = true),
    IconPath(
        "M169 103C170.66 103 172 104.34 172 106C172 107.66 170.66 109 169 109" +
            "C167.34 109 166 107.66 166 106C166 104.34 167.34 103 169 103Z",
        Fill.ACCENT,
    ),
)

@Composable
internal fun OnboardingNoInternetIcon(modifier: Modifier = Modifier) =
    OnboardingIllustration(noNetPaths, Size(179.5f, 123.5f), modifier, Offset(19.25f, 15.25f))

@Composable
internal fun OnboardingTrialIcon(modifier: Modifier = Modifier) =
    OnboardingIllustration(trialPaths, Size(168.5f, 110f), modifier, Offset(15f, 15f))

@Composable
private fun OnboardingIllustration(
    paths: List<IconPath>,
    viewport: Size,
    modifier: Modifier = Modifier,
    // Artwork bounds inside the source SVG. The source viewports pad the
    // drawing (import 180x140 around a 145x99 drawing), so fitting the
    // whole viewport rendered every step icon far smaller than Kristin's
    // mockups. Cropping to the bounds makes the canvas size the size
    // she measured (import 146x100, trial 168x110, no-net 180x124).
    origin: Offset = Offset.Zero,
) {
    val colors = onboardingColors()
    val stroke = colors.iconStroke
    val accent = if (colors.dark) Color(0xFF93C5FD) else Color(0xFF3B82F6)
    fun fillColor(fill: Fill): Color? = when (fill) {
        Fill.PALE -> Color(0xFFF8FAFC)
        Fill.SCREEN -> Color(0xFFE2E8F0)
        Fill.GREY -> Color(0xFFCBD5E1)
        Fill.ACCENT -> accent
        Fill.WHITE -> Color.White
        Fill.ICE -> Color(0xFFEFF6FF)
        Fill.STROKE -> stroke
        Fill.NONE -> null
        Fill.DARK_BG -> Color(0xFF2A2A2A)
        Fill.DARK_CARD -> Color(0xFF383838)
        Fill.DARK_INNER -> Color(0xFF353535)
        Fill.DARK_GREY73 -> Color(0xFF737373)
        Fill.DARK_GREY4E -> Color(0xFF4E5259)
        Fill.DARK_GREY66 -> Color(0xFF666666)
        Fill.DARK_CHECK_STROKE -> Color(0xFF6B7280)
    }
    Canvas(modifier = modifier) {
        val scaleFactor = minOf(size.width / viewport.width, size.height / viewport.height)
        val dx = (size.width - viewport.width * scaleFactor) / 2f
        val dy = (size.height - viewport.height * scaleFactor) / 2f
        scale(scaleFactor, scaleFactor, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            translate(dx / scaleFactor - origin.x, dy / scaleFactor - origin.y) {
                paths.forEach { iconPath ->
                    val path: Path = PathParser().parsePathString(iconPath.data).toPath()
                    val effectiveFill =
                        if (colors.dark) iconPath.darkFill ?: iconPath.fill else iconPath.fill
                    val pathAlpha = if (colors.dark) iconPath.darkAlpha else 1f
                    val fillColor: Color? = fillColor(effectiveFill)?.copy(alpha = pathAlpha)
                    // The ICE slash halo is a stroke in its fill color,
                    // not a filled shape.
                    if (fillColor != null && iconPath.fill != Fill.ICE) {
                        drawPath(path, fillColor)
                    }
                    if (iconPath.strokeWidth > 0f) {
                        drawPath(
                            path = path,
                            color = when {
                                iconPath.fill == Fill.ICE -> fillColor ?: stroke
                                iconPath.accentStroke -> accent
                                colors.dark && iconPath.darkStrokeFill != null ->
                                    fillColor(iconPath.darkStrokeFill) ?: stroke
                                else -> stroke
                            },
                            style = Stroke(
                                width = iconPath.strokeWidth,
                                cap = if (iconPath.roundCaps) StrokeCap.Round else StrokeCap.Butt,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }
        }
    }
}
