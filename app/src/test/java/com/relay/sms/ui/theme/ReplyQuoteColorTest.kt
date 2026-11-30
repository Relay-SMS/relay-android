/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 item 18 — the reply quote's background
 * ([darkerQuoteColor]): the host bubble's ACTUAL colour darkened
 * toward black by 18% — green → darker green, blue → darker
 * blue, a custom colour → a darker shade of itself, incoming
 * grey → darker grey. Nothing is hardcoded per colour: the same
 * rule covers every bubble, including a gradient bubble (whose
 * caller passes its resolved base colour).
 *
 * The expected hexes are asserted on [Color.toArgb] (the 8-bit
 * rounding of the lerped float channels), not on `Color` equality:
 * `lerp` works in float space, so the lerped colour is never
 * exactly equal to an int-constructed `Color` — `toArgb` is the
 * value that actually renders.
 *
 * The contrast locks follow the BubbleEncryptionColorsTest
 * precedent: a ratio that lives only in a comment ends up
 * justifying a choice it does not support — so the white-on-
 * darker-green ratio is asserted here, not just documented.
 */
class ReplyQuoteColorTest {

    private companion object {
        /** WCAG 2.1 AA bar for normal text — the quote body is 12sp. */
        const val AA_NORMAL_TEXT = 4.5

        const val TOLERANCE = 0.01
    }

    /** sRGB channel → linear, WCAG formula (same as BubbleEncryptionColorsTest). */
    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.039_28) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    /** Relative luminance, WCAG formula. */
    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test
    fun `plain green bubble darkens to a darker green`() {
        assertThat(darkerQuoteColor(PlainOutgoingGreen).toArgb())
            .isEqualTo(0xFF308A02.toInt())
    }

    @Test
    fun `brand blue bubble darkens to a darker blue`() {
        assertThat(darkerQuoteColor(BrandBlue).toArgb())
            .isEqualTo(0xFF1941B1.toInt())
    }

    @Test
    fun `custom bubble color darkens to a darker shade of itself`() {
        assertThat(darkerQuoteColor(Color(0xFFC2185B)).toArgb())
            .isEqualTo(0xFF9F144B.toInt())
    }

    @Test
    fun `incoming light bubble darkens to a darker grey`() {
        assertThat(darkerQuoteColor(BubbleIncomingLight).toArgb())
            .isEqualTo(0xFFBFBFC1.toInt())
    }

    @Test
    fun `incoming dark bubble darkens to a darker grey`() {
        assertThat(darkerQuoteColor(BubbleIncomingDark).toArgb())
            .isEqualTo(0xFF222222.toInt())
    }

    @Test
    fun `a gradient bubble darkens from its resolved base color`() {
        // A gradient bubble has no single hex — its caller passes
        // the resolved base colour (the gradient's top colour).
        // The quote is a darker shade of THAT colour, so it still
        // reads as the same family as the visible bubble.
        val gradientTop = Color(0xFF6F6A59)
        val darkened = darkerQuoteColor(gradientTop)
        assertThat(darkened.toArgb()).isEqualTo(0xFF5B5749.toInt())
        assertThat(darkened.red).isLessThan(gradientTop.red)
        assertThat(darkened.green).isLessThan(gradientTop.green)
        assertThat(darkened.blue).isLessThan(gradientTop.blue)
    }

    @Test
    fun `darkening never changes the hue family or the alpha`() {
        // Every channel shrinks by the same factor, so the ratios
        // between channels — the hue — survive, and the alpha is
        // untouched (the quote is opaque, like the bubble).
        val colors = listOf(
            PlainOutgoingGreen,
            BrandBlue,
            Color(0xFFC2185B),
            BubbleIncomingLight,
            BubbleIncomingDark,
        )
        for (color in colors) {
            val darkened = darkerQuoteColor(color)
            assertThat(darkened.red).isLessThan(color.red)
            assertThat(darkened.green).isLessThan(color.green)
            assertThat(darkened.blue).isLessThan(color.blue)
            assertThat(darkened.alpha).isEqualTo(color.alpha)
            // Green stays green-dominant, blue stays blue-dominant.
            assertThat(darkened.green >= darkened.red).isEqualTo(color.green >= color.red)
            assertThat(darkened.blue >= darkened.red).isEqualTo(color.blue >= color.red)
        }
    }

    @Test
    fun `black stays black and white darkens to light grey`() {
        assertThat(darkerQuoteColor(Color.Black).toArgb())
            .isEqualTo(Color.Black.toArgb())
        assertThat(darkerQuoteColor(Color.White).toArgb())
            .isEqualTo(0xFFD1D1D1.toInt())
    }

    @Test
    fun `white on the darker green improves to 4-41 to 1`() {
        // Darkening only ever RAISES the outgoing text contrast:
        // the plain green's 3.09:1 (accepted by design) becomes
        // 4.41:1 on the quote — just under AA, but better than the
        // bubble itself, so the quote never reads worse than its
        // host.
        val ratio = contrast(Color.White, darkerQuoteColor(PlainOutgoingGreen))

        assertThat(ratio).isGreaterThan(3.09)
        assertThat(ratio).isWithin(TOLERANCE).of(4.41)
    }

    @Test
    fun `white on the darker blue improves past the AA bar`() {
        // 6.63:1 on the blue → 8.63:1 on the darker blue.
        val ratio = contrast(Color.White, darkerQuoteColor(BrandBlue))

        assertThat(ratio).isGreaterThan(AA_NORMAL_TEXT)
        assertThat(ratio).isWithin(TOLERANCE).of(8.63)
    }

    @Test
    fun `dark text on the darker incoming grey stays readable in light mode`() {
        // onSurface (#1B1B1B) on the darkened incoming light grey
        // is 9.38:1 — far above the bar, so the incoming quote
        // keeps the bubble's own text colour.
        val ratio = contrast(
            Color(0xFF1B1B1B),
            darkerQuoteColor(BubbleIncomingLight),
        )

        assertThat(ratio).isGreaterThan(AA_NORMAL_TEXT)
        assertThat(ratio).isWithin(TOLERANCE).of(9.38)
    }
}
