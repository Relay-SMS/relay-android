/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import com.relay.sms.ui.theme.ConversationBackground
import org.junit.jupiter.api.Test

/**
 * Round 72 — the floating bars' glass: the scrim's veil colour
 * and gradient stops are pure decisions, so they are locked here
 * on plain JVM. The blur itself (a [BlurEffect] over a second
 * copy of the background image) and the rendered gradient are
 * Compose drawing, not unit-testable — they need a device check
 * (background showing behind the header/composer, bars fading
 * into the thread, text staying readable).
 */
class GlassBarBackgroundTest {

    private val themeBackground = Color(0xFF1B1B1B)

    @Test
    fun `no background veils with the theme background`() {
        assertThat(glassVeilColor(null, hasImage = false, isDark = true, themeBackground))
            .isEqualTo(themeBackground)
        assertThat(
            glassVeilColor(
                ConversationBackground(),
                hasImage = false,
                isDark = false,
                themeBackground,
            ),
        ).isEqualTo(themeBackground)
    }

    @Test
    fun `solid colour background veils with its own colour`() {
        val solid = ConversationBackground(colorArgb = 0xFF1E4FD8.toInt())
        assertThat(glassVeilColor(solid, hasImage = false, isDark = true, themeBackground))
            .isEqualTo(Color(0xFF1E4FD8.toInt()))
        assertThat(glassVeilColor(solid, hasImage = false, isDark = false, themeBackground))
            .isEqualTo(Color(0xFF1E4FD8.toInt()))
    }

    @Test
    fun `image background veils black in dark theme and white in light theme`() {
        val image = ConversationBackground(imagePath = "chat-backgrounds/bg_7.jpg")
        assertThat(glassVeilColor(image, hasImage = true, isDark = true, themeBackground))
            .isEqualTo(Color.Black)
        assertThat(glassVeilColor(image, hasImage = true, isDark = false, themeBackground))
            .isEqualTo(Color.White)
    }

    @Test
    fun `image path with a missing file veils as the default background`() {
        // The caller passes hasImage = false when the stored file
        // is gone (the thread then renders the theme background):
        // a black/white veil there would tint the bars for nothing.
        val image = ConversationBackground(imagePath = "chat-backgrounds/gone.jpg")
        assertThat(glassVeilColor(image, hasImage = false, isDark = true, themeBackground))
            .isEqualTo(themeBackground)
        assertThat(glassVeilColor(image, hasImage = false, isDark = false, themeBackground))
            .isEqualTo(themeBackground)
    }

    @Test
    fun `top scrim is strongest at the very top and transparent at the inner edge`() {
        val stops = glassScrimStops(GlassBarEdge.TOP)
        assertThat(stops.first().first).isEqualTo(0f)
        assertThat(stops.first().second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        assertThat(stops.last().first).isEqualTo(1f)
        assertThat(stops.last().second).isEqualTo(0f)
        // Monotonically fading toward the middle, fractions in order.
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder(Comparator.reverseOrder<Float>())
        assertThat(alphas).containsNoDuplicates()
    }

    @Test
    fun `bottom scrim is transparent at the inner edge and strongest at the very bottom`() {
        val stops = glassScrimStops(GlassBarEdge.BOTTOM)
        assertThat(stops.first().first).isEqualTo(0f)
        assertThat(stops.first().second).isEqualTo(0f)
        assertThat(stops.last().first).isEqualTo(1f)
        assertThat(stops.last().second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        // Monotonically strengthening toward the bottom, fractions in order.
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder()
        assertThat(alphas).containsNoDuplicates()
    }

    @Test
    fun `both scrims share the same peak and midpoint strength`() {
        val top = glassScrimStops(GlassBarEdge.TOP)
        val bottom = glassScrimStops(GlassBarEdge.BOTTOM)
        assertThat(top.map { it.second }).contains(GLASS_SCRIM_PEAK_ALPHA)
        assertThat(bottom.map { it.second }).contains(GLASS_SCRIM_PEAK_ALPHA)
        // No stop is ever stronger than the peak.
        assertThat(top.map { it.second }.all { it <= GLASS_SCRIM_PEAK_ALPHA }).isTrue()
        assertThat(bottom.map { it.second }.all { it <= GLASS_SCRIM_PEAK_ALPHA }).isTrue()
        // The midpoints mirror each other: the fade is symmetric.
        assertThat(top[1].second).isEqualTo(bottom[1].second)
    }
}
