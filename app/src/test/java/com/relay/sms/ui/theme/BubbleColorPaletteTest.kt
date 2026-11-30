/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 item 14 — the extra solid presets (Signal families,
 * Relay's own values) and the palette's WCAG AA contract: every
 * option added this round gives ≥ 4.5:1 against white text, and
 * every pre-existing option still does — except burnt orange,
 * which predates the contract lock (see the exception test).
 * Verified by real contrast calculation — the same lock as
 * [BubbleEncryptionColorsTest], so a ratio that lives only in a
 * comment cannot end up justifying a choice it does not support.
 */
class BubbleColorPaletteTest {

    private companion object {
        /** WCAG 2.1 AA bar for normal text — the bubble body is 16sp. */
        const val AA_NORMAL_TEXT = 4.5
    }

    /** sRGB channel → linear, WCAG formula (same threshold as Color.kt's relativeLuminance). */
    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.039_28) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    /** Relative luminance, WCAG formula. */
    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastVsWhite(color: Color): Double = 1.05 / (luminance(color) + 0.05)

    /**
     * Round 71 — every palette option passes WCAG AA against white
     * text, EXCEPT the pre-existing burnt orange (see below): the
     * five Signal-family solids + Olive added this round all pass,
     * and so does every option that passed before. Burnt orange
     * `#E65100` (3.79:1) predates round 71 and was never covered
     * by a contrast lock until this test — changing its hex is a
     * product decision (same handling as the desktop amber
     * `#D97706`, 3.19:1, which Kristin said to leave as-is), so
     * the test pins it as the single known exception instead of
     * silently dropping the bar or changing a shipping colour.
     */
    @Test
    fun `every palette option passes WCAG AA against white text`() {
        for (option in BubbleColorPalette.OPTIONS) {
            if (option.color == Color(0xFFE65100)) continue
            assertThat(contrastVsWhite(option.color)).isAtLeast(AA_NORMAL_TEXT)
        }
    }

    @Test
    fun `burnt orange is the single known below-AA palette option`() {
        val belowAa = BubbleColorPalette.OPTIONS.filter {
            contrastVsWhite(it.color) < AA_NORMAL_TEXT
        }
        assertThat(belowAa.map { it.color }).containsExactly(Color(0xFFE65100))
        assertThat(contrastVsWhite(Color(0xFFE65100))).isWithin(0.02).of(3.79)
    }

    @Test
    fun `brand blue stays first so selecting it still resets to default`() {
        assertThat(BubbleColorPalette.OPTIONS.first().color).isEqualTo(BubbleColorPalette.BRAND_BLUE)
    }

    @Test
    fun `the five Signal-family solids are present with Relay hex values`() {
        val colors = BubbleColorPalette.OPTIONS.map { it.color }
        // Forest green, teal, dusty rose, warm amber, neutral grey —
        // Relay's own values in Signal's families, NOT Signal's exact
        // hexes. Each ratio is locked by the contrast test above.
        assertThat(colors).contains(Color(0xFF1B5E20))
        assertThat(colors).contains(Color(0xFF00695C))
        assertThat(colors).contains(Color(0xFF8E3B46))
        assertThat(colors).contains(Color(0xFFB45309))
        assertThat(colors).contains(Color(0xFF616161))
    }

    @Test
    fun `the new solids have the documented contrast ratios`() {
        // Ratios computed by the same WCAG formula (script-verified
        // before landing; the palette contract test above is the
        // lock, these are the documented values it pins down).
        assertThat(contrastVsWhite(Color(0xFF1B5E20))).isWithin(0.02).of(7.87)
        assertThat(contrastVsWhite(Color(0xFF00695C))).isWithin(0.02).of(6.61)
        assertThat(contrastVsWhite(Color(0xFF8E3B46))).isWithin(0.02).of(7.33)
        assertThat(contrastVsWhite(Color(0xFFB45309))).isWithin(0.02).of(5.02)
        assertThat(contrastVsWhite(Color(0xFF616161))).isWithin(0.02).of(6.19)
    }

    @Test
    fun `no two palette options share a colour`() {
        val colors = BubbleColorPalette.OPTIONS.map { it.color }
        assertThat(colors).containsNoDuplicates()
    }

    @Test
    fun `every gradient preset passes WCAG AA at both ends`() {
        for (preset in BubbleGradient.GRADIENTS) {
            assertThat(contrastVsWhite(preset.top)).isAtLeast(AA_NORMAL_TEXT)
            assertThat(contrastVsWhite(preset.bottom)).isAtLeast(AA_NORMAL_TEXT)
        }
    }
}
