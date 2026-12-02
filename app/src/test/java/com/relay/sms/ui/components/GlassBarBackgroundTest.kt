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
    fun `top scrim holds full strength then feathers to transparent at the inner edge`() {
        // The feather: full strength through the bar, then a
        // soft falloff over the feather strip instead of a fade
        // across the whole bar.
        val feather = 0.15f
        val stops = glassScrimStops(GlassBarEdge.TOP, feather)
        assertThat(stops.first().first).isEqualTo(0f)
        assertThat(stops.first().second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        assertThat(stops.last().first).isEqualTo(1f)
        assertThat(stops.last().second).isEqualTo(0f)
        // The hold: full strength until the feather starts.
        assertThat(stops[1].first).isEqualTo(1f - feather)
        assertThat(stops[1].second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        // The feather: a smooth ramp to transparent.
        assertThat(stops[2].second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA * 0.5f)
        // Monotonically fading toward the middle, fractions in order.
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder(Comparator.reverseOrder<Float>())
    }

    @Test
    fun `bottom scrim feathers in from the inner edge then holds full strength to the very bottom`() {
        val feather = 0.15f
        val stops = glassScrimStops(GlassBarEdge.BOTTOM, feather)
        assertThat(stops.first().first).isEqualTo(0f)
        assertThat(stops.first().second).isEqualTo(0f)
        assertThat(stops.last().first).isEqualTo(1f)
        assertThat(stops.last().second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        // The feather: a smooth ramp from transparent over the first 15%.
        assertThat(stops[1].second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA * 0.5f)
        assertThat(stops[2].first).isEqualTo(feather)
        assertThat(stops[2].second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
        // Monotonically strengthening toward the bottom, fractions in order.
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder()
    }

    @Test
    fun `both scrims share the same peak and mirror each other's feather`() {
        val feather = 0.15f
        val top = glassScrimStops(GlassBarEdge.TOP, feather)
        val bottom = glassScrimStops(GlassBarEdge.BOTTOM, feather)
        assertThat(top.map { it.second }).contains(GLASS_SCRIM_PEAK_ALPHA)
        assertThat(bottom.map { it.second }).contains(GLASS_SCRIM_PEAK_ALPHA)
        // No stop is ever stronger than the peak.
        assertThat(top.map { it.second }.all { it <= GLASS_SCRIM_PEAK_ALPHA }).isTrue()
        assertThat(bottom.map { it.second }.all { it <= GLASS_SCRIM_PEAK_ALPHA }).isTrue()
        // The ramp midpoints mirror each other: the top feather's
        // half-strength point sits at 1 - feather/2, the bottom's
        // at feather/2 — the falloff is the same width on both bars.
        val topMid = top.first { it.second == GLASS_SCRIM_PEAK_ALPHA * 0.5f }.first
        val bottomMid = bottom.first { it.second == GLASS_SCRIM_PEAK_ALPHA * 0.5f }.first
        assertThat(topMid).isEqualTo(1f - feather / 2f)
        assertThat(bottomMid).isEqualTo(feather / 2f)
    }

    @Test
    fun `explicit peak alpha drives every stop`() {
        // Flat backgrounds veil stronger than the frosted-blur
        // peak; the stops must follow the caller's peak, never
        // exceed it, and still feather to transparent.
        val stops = glassScrimStops(GlassBarEdge.TOP, 0.4f, GLASS_FLAT_PEAK_ALPHA)
        assertThat(stops.first().second).isEqualTo(GLASS_FLAT_PEAK_ALPHA)
        assertThat(stops.map { it.second }.all { it <= GLASS_FLAT_PEAK_ALPHA }).isTrue()
        assertThat(stops.last().second).isEqualTo(0f)
        assertThat(GLASS_SCRIM_PEAK_ALPHA).isLessThan(GLASS_FLAT_PEAK_ALPHA)
    }
}
