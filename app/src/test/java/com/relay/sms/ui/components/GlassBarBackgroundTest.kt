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
 * Round 72 — the floating bars' gradient feather: the scrim's
 * veil colour and gradient stops are pure decisions, so they
 * are locked here on plain JVM. The rendered gradient is
 * Compose drawing, not unit-testable — it needs a device check
 * (content showing through behind the header/composer, bars
 * fading into the thread, text staying readable).
 */
class GlassBarBackgroundTest {

    private val themeBackground = Color(0xFF1B1B1B)

    @Test
    fun `no background veils with the theme background`() {
        assertThat(glassVeilColor(null, themeBackground)).isEqualTo(themeBackground)
        assertThat(glassVeilColor(ConversationBackground(), themeBackground))
            .isEqualTo(themeBackground)
    }

    @Test
    fun `solid colour background veils with its own colour`() {
        val solid = ConversationBackground(colorArgb = 0xFF1E4FD8.toInt())
        assertThat(glassVeilColor(solid, themeBackground))
            .isEqualTo(Color(0xFF1E4FD8.toInt()))
    }

    @Test
    fun `image background veils exactly like no background`() {
        // Kristin, 2026-12-02: one gradient treatment for every
        // chat — a background image gets the same theme-colour
        // feather as no background, never a black/white veil or
        // a blurred copy of the image.
        val image = ConversationBackground(imagePath = "chat-backgrounds/bg_7.jpg")
        assertThat(glassVeilColor(image, themeBackground)).isEqualTo(themeBackground)
        assertThat(glassVeilColor(image, themeBackground))
            .isEqualTo(glassVeilColor(null, themeBackground))
    }

    @Test
    fun `header feather is long and footer reach clears the resting bubble`() {
        // Header: a long dissolve into the list (88-112dp).
        assertThat(glassFeatherReachDp(GlassBarEdge.TOP)).isAtLeast(88f)
        assertThat(glassFeatherReachDp(GlassBarEdge.TOP)).isAtMost(112f)
        assertThat(glassFeatherFadeDp(GlassBarEdge.TOP))
            .isEqualTo(glassFeatherReachDp(GlassBarEdge.TOP))
        // Footer: the fade reaches only a short way above the
        // bar (the latest bubble rests 24dp above it and must
        // not be darkened), but the total fade is longer —
        // shifted down into the bar so it still dissolves.
        assertThat(glassFeatherReachDp(GlassBarEdge.BOTTOM)).isAtMost(24f)
        assertThat(glassFeatherFadeDp(GlassBarEdge.BOTTOM))
            .isGreaterThan(glassFeatherReachDp(GlassBarEdge.BOTTOM))
    }

    @Test
    fun `top scrim holds full strength then feathers multi-stop to transparent`() {
        // A header fade starting before the midpoint (the
        // feather is longer than half the extended layer): no
        // 0.5 clamp may shorten it.
        val stops = glassScrimStops(GlassBarEdge.TOP, 0.4f, 1f)
        assertThat(stops.first()).isEqualTo(0f to GLASS_SCRIM_PEAK_ALPHA)
        assertThat(stops[1]).isEqualTo(0.4f to GLASS_SCRIM_PEAK_ALPHA)
        assertThat(stops.last()).isEqualTo(1f to 0f)
        // Multi-stop smoothstep: quarter steps through the fade.
        assertThat(stops.size).isAtLeast(6)
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder(Comparator.reverseOrder<Float>())
        // The midpoint of the fade is half strength.
        val mid = stops.first { kotlin.math.abs(it.first - 0.7f) < 0.001f }
        assertThat(mid.second).isEqualTo(GLASS_SCRIM_PEAK_ALPHA * 0.5f)
    }

    @Test
    fun `bottom scrim feathers in then holds full strength to the very bottom`() {
        val stops = glassScrimStops(GlassBarEdge.BOTTOM, 0f, 0.45f)
        assertThat(stops.first()).isEqualTo(0f to 0f)
        assertThat(stops.last()).isEqualTo(1f to GLASS_SCRIM_PEAK_ALPHA)
        assertThat(stops.size).isAtLeast(6)
        val fractions = stops.map { it.first }
        assertThat(fractions).isInOrder()
        val alphas = stops.map { it.second }
        assertThat(alphas).isInOrder()
        // Full strength is reached where the fade ends (inside
        // the bar) and held from there to the bottom.
        assertThat(stops.first { it.first == 0.45f }.second)
            .isEqualTo(GLASS_SCRIM_PEAK_ALPHA)
    }

    @Test
    fun `explicit peak alpha drives every stop and is never exceeded`() {
        val stops = glassScrimStops(GlassBarEdge.TOP, 0.4f, 1f, 0.5f)
        assertThat(stops.first().second).isEqualTo(0.5f)
        assertThat(stops.map { it.second }.all { it <= 0.5f }).isTrue()
        assertThat(stops.last().second).isEqualTo(0f)
        // The one peak for every chat: strong enough to keep
        // the bar text readable over what shows through, short
        // of opaque so the content still shows.
        assertThat(GLASS_SCRIM_PEAK_ALPHA).isGreaterThan(0.6f)
        assertThat(GLASS_SCRIM_PEAK_ALPHA).isLessThan(0.85f)
    }
}
