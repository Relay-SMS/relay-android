/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 72 — the bottom menu's colours (Kristin 2026-11-30, the
 * Signal pattern): light mode keeps the blue active tab; dark mode
 * keeps ONE icon/label colour active or not and marks the active
 * tab with a lighter-grey pill behind the icon only.
 */
class BottomMenuColorsTest {

    private val brandBlue = Color(0xFF1E4FD8)
    private val primaryContainer = Color(0xFFD6E2FF)
    private val onSurfaceVariant = Color(0xFF625B71)

    @Test
    fun `light mode active tab is brand blue with the primary container pill`() {
        val colors = bottomMenuColors(
            isDark = false,
            surface = Color.White,
            onSurface = Color.Black,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = primaryContainer,
            brandBlue = brandBlue,
        )
        assertThat(colors.selectedIcon).isEqualTo(brandBlue)
        assertThat(colors.selectedText).isEqualTo(brandBlue)
        assertThat(colors.indicator).isEqualTo(primaryContainer)
        assertThat(colors.unselectedIcon).isEqualTo(onSurfaceVariant)
        assertThat(colors.unselectedText).isEqualTo(onSurfaceVariant)
    }

    @Test
    fun `dark mode icons and labels keep the same colour active or not`() {
        val colors = bottomMenuColors(
            isDark = true,
            surface = Color.Black,
            onSurface = Color.White,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = primaryContainer,
            brandBlue = brandBlue,
        )
        assertThat(colors.selectedIcon).isEqualTo(colors.unselectedIcon)
        assertThat(colors.selectedIcon).isEqualTo(Color.White)
        assertThat(colors.selectedText).isEqualTo(colors.unselectedText)
        assertThat(colors.selectedText).isEqualTo(Color.White)
    }

    @Test
    fun `dark mode pill is lighter than the bar and darker than the icon`() {
        // AMOLED true black bar: the pill must read as a lighter
        // grey behind the icon, and stay dark enough that the light
        // icon on it still reads.
        val colors = bottomMenuColors(
            isDark = true,
            surface = Color.Black,
            onSurface = Color.White,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = primaryContainer,
            brandBlue = brandBlue,
        )
        assertThat(colors.indicator.luminance()).isGreaterThan(Color.Black.luminance())
        assertThat(colors.indicator.luminance()).isLessThan(Color.White.luminance())
    }

    @Test
    fun `dark mode pill lightens with the surface instead of a fixed grey`() {
        // A dark-navy surface (dynamic colours) gets a lighter pill
        // than a black one — the pill follows the bar, it is not a
        // hardcoded grey that would vanish on a lighter dark bar.
        val onBlack = bottomMenuColors(
            isDark = true,
            surface = Color.Black,
            onSurface = Color.White,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = primaryContainer,
            brandBlue = brandBlue,
        )
        val onNavy = bottomMenuColors(
            isDark = true,
            surface = Color(0xFF1B1B1F),
            onSurface = Color.White,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = primaryContainer,
            brandBlue = brandBlue,
        )
        assertThat(onNavy.indicator.luminance())
            .isGreaterThan(onBlack.indicator.luminance())
    }

    @Test
    fun `light dynamic dark pill gets a white active icon`() {
        val colors = bottomMenuColors(
            isDark = false,
            surface = Color.White,
            onSurface = Color.Black,
            onSurfaceVariant = onSurfaceVariant,
            primaryContainer = Color(0xFF2B2B2B),
            brandBlue = Color(0xFF1B1B1B),
        )
        assertThat(colors.selectedIcon).isEqualTo(Color.White)
    }
}
