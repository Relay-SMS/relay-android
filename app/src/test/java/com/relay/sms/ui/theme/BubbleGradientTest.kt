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
 * Round 71 item 14 — the viewport-anchored gradient: the topmost
 * visible outgoing bubble gets the top colour, the bottommost the
 * bottom colour, the ones between evenly spaced — and the
 * interpolation itself. Pure functions, no Compose runtime needed.
 */
class BubbleGradientTest {

    @Test
    fun `the olive gradient starts at Kristin's olive`() {
        assertThat(BubbleGradient.OLIVE.top).isEqualTo(Color(0xFF6F6A59))
        assertThat(BubbleGradient.OLIVE.id).isEqualTo("olive")
    }

    @Test
    fun `four presets with unique stable ids`() {
        assertThat(BubbleGradient.GRADIENTS).hasSize(4)
        val ids = BubbleGradient.GRADIENTS.map { it.id }
        assertThat(ids).containsNoDuplicates()
        assertThat(ids).containsExactly("olive", "blue", "violet", "teal").inOrder()
    }

    @Test
    fun `byId resolves known ids and null for unknown ones`() {
        assertThat(BubbleGradient.byId("olive")).isEqualTo(BubbleGradient.OLIVE)
        assertThat(BubbleGradient.byId("blue")).isEqualTo(BubbleGradient.BLUE)
        assertThat(BubbleGradient.byId("violet")).isEqualTo(BubbleGradient.VIOLET)
        assertThat(BubbleGradient.byId("teal")).isEqualTo(BubbleGradient.TEAL)
        assertThat(BubbleGradient.byId("rainbow")).isNull()
        assertThat(BubbleGradient.byId(null)).isNull()
        assertThat(BubbleGradient.byId("")).isNull()
    }

    @Test
    fun `isKnownId matches byId`() {
        assertThat(BubbleGradient.isKnownId("olive")).isTrue()
        assertThat(BubbleGradient.isKnownId("rainbow")).isFalse()
        assertThat(BubbleGradient.isKnownId(null)).isFalse()
    }

    @Test
    fun `colorAt returns the top colour at fraction 0 and the bottom at fraction 1`() {
        assertThat(BubbleGradient.colorAt(BubbleGradient.OLIVE, 0f))
            .isEqualTo(BubbleGradient.OLIVE.top)
        assertThat(BubbleGradient.colorAt(BubbleGradient.OLIVE, 1f))
            .isEqualTo(BubbleGradient.OLIVE.bottom)
    }

    @Test
    fun `colorAt interpolates the midpoint channel by channel`() {
        val mid = BubbleGradient.colorAt(BubbleGradient.BLUE, 0.5f)
        // Brand blue #1E4FD8 → #4668E8: each channel lands within
        // one step (of 255) of the arithmetic mean — the lerp is
        // linear in sRGB, so the mean is the exact expectation.
        val expectedRed = (0x1E + 0x46) / 2f / 255f
        val expectedGreen = (0x4F + 0x68) / 2f / 255f
        val expectedBlue = (0xD8 + 0xE8) / 2f / 255f
        assertThat(mid.red).isWithin(0.01f).of(expectedRed)
        assertThat(mid.green).isWithin(0.01f).of(expectedGreen)
        assertThat(mid.blue).isWithin(0.01f).of(expectedBlue)
    }

    @Test
    fun `colorAt clamps fractions outside 0 to 1`() {
        assertThat(BubbleGradient.colorAt(BubbleGradient.TEAL, -0.5f))
            .isEqualTo(BubbleGradient.TEAL.top)
        assertThat(BubbleGradient.colorAt(BubbleGradient.TEAL, 1.5f))
            .isEqualTo(BubbleGradient.TEAL.bottom)
    }

    @Test
    fun `no gradient or no visible bubble means no colours`() {
        assertThat(BubbleGradient.colorsForVisibleOutgoing(null, listOf(1L, 2L))).isEmpty()
        assertThat(BubbleGradient.colorsForVisibleOutgoing(BubbleGradient.OLIVE, emptyList()))
            .isEmpty()
    }

    @Test
    fun `a single visible bubble gets the top colour`() {
        val colors = BubbleGradient.colorsForVisibleOutgoing(BubbleGradient.OLIVE, listOf(42L))
        assertThat(colors).containsExactly(42L, BubbleGradient.OLIVE.top.toArgb())
    }

    @Test
    fun `two visible bubbles get the top and bottom colours`() {
        val colors = BubbleGradient.colorsForVisibleOutgoing(
            BubbleGradient.BLUE,
            listOf(11L, 22L),
        )
        assertThat(colors).containsExactly(
            11L,
            BubbleGradient.BLUE.top.toArgb(),
            22L,
            BubbleGradient.BLUE.bottom.toArgb(),
        )
    }

    @Test
    fun `three visible bubbles get top, middle and bottom`() {
        val colors = BubbleGradient.colorsForVisibleOutgoing(
            BubbleGradient.VIOLET,
            listOf(1L, 2L, 3L),
        )
        assertThat(colors[1L]).isEqualTo(BubbleGradient.VIOLET.top.toArgb())
        assertThat(colors[2L])
            .isEqualTo(BubbleGradient.colorAt(BubbleGradient.VIOLET, 0.5f).toArgb())
        assertThat(colors[3L]).isEqualTo(BubbleGradient.VIOLET.bottom.toArgb())
    }

    @Test
    fun `the interpolation is evenly spaced across many visible bubbles`() {
        val ids = listOf(1L, 2L, 3L, 4L, 5L)
        val colors = BubbleGradient.colorsForVisibleOutgoing(BubbleGradient.TEAL, ids)
        assertThat(colors).hasSize(5)
        for ((index, id) in ids.withIndex()) {
            val fraction = index.toFloat() / (ids.size - 1)
            assertThat(colors[id])
                .isEqualTo(BubbleGradient.colorAt(BubbleGradient.TEAL, fraction).toArgb())
        }
    }

    @Test
    fun `the input order is the screen order, top first`() {
        // The caller passes ids top-to-bottom; the map must not
        // re-sort them (an incoming bubble filtered out upstream
        // must not shift the fractions of the ones that remain).
        val colors = BubbleGradient.colorsForVisibleOutgoing(
            BubbleGradient.OLIVE,
            listOf(9L, 7L, 5L),
        )
        val ordered = colors.keys.toList()
        assertThat(ordered).containsExactly(9L, 7L, 5L).inOrder()
        assertThat(colors[9L]).isEqualTo(BubbleGradient.OLIVE.top.toArgb())
        assertThat(colors[5L]).isEqualTo(BubbleGradient.OLIVE.bottom.toArgb())
    }
}
