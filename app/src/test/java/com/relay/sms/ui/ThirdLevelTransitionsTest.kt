/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-22 — third-level Settings screens zoom in from the
 * center instead of a third left-slide. These pins keep the level audit
 * honest: the screens a section sub-screen opens are third-level, the
 * screens the landing opens directly are not, and `ProLicense` (level 2)
 * is never mistaken for `License` (level 3) by a substring match.
 */
class ThirdLevelTransitionsTest {

    private fun route(name: String) = "com.relay.sms.ui.navigation.$name"

    @Test
    fun `screens opened from a section sub-screen are third level`() {
        for (name in listOf(
            "SafetyCallSetup",
            "Emergency",
            "EmergencySetup",
            "Blocked",
            "Backup",
            "Migration",
            "CustomCategories",
            "ErrorLog",
            "License",
        )) {
            assertThat(isThirdLevelSettingsRoute(route(name))).isTrue()
        }
    }

    @Test
    fun `screens the landing opens directly stay level two`() {
        for (name in listOf(
            "Settings",
            "ProLicense",
            "LinkedDevices",
            "Encryption",
            "Advanced",
            "Help",
            "About",
            "Conversations",
            "Thread",
        )) {
            assertThat(isThirdLevelSettingsRoute(route(name))).isFalse()
        }
    }

    @Test
    fun `route arguments do not defeat the match`() {
        assertThat(isThirdLevelSettingsRoute(route("Emergency") + "?from=notification"))
            .isTrue()
        assertThat(routeSimpleName(null)).isNull()
        assertThat(isThirdLevelSettingsRoute(null)).isFalse()
    }

    @Test
    fun `blocked and categories zoom only when opened from settings`() {
        val fallbackEnter = EnterTransition.None
        val fallbackExit = ExitTransition.None
        assertThat(thirdLevelEnterFromSettings(route("Settings"), fallbackEnter))
            .isSameInstanceAs(zoomFromCenterEnter)
        assertThat(thirdLevelEnterFromSettings(route("Conversations"), fallbackEnter))
            .isSameInstanceAs(fallbackEnter)
        assertThat(thirdLevelPopExitToSettings(route("Settings"), fallbackExit))
            .isSameInstanceAs(zoomToCenterPopExit)
        assertThat(thirdLevelPopExitToSettings(route("Conversations"), fallbackExit))
            .isSameInstanceAs(fallbackExit)
    }

    @Test
    fun `the screen underneath recedes only for a third level target`() {
        val fallbackEnter = EnterTransition.None
        val fallbackExit = ExitTransition.None
        assertThat(underThirdLevelExit(route("SafetyCallSetup"), fallbackExit))
            .isSameInstanceAs(zoomUnderExit)
        assertThat(underThirdLevelExit(route("ProLicense"), fallbackExit))
            .isSameInstanceAs(fallbackExit)
        assertThat(underThirdLevelPopEnter(route("EmergencySetup"), fallbackEnter))
            .isSameInstanceAs(zoomUnderPopEnter)
        assertThat(underThirdLevelPopEnter(route("Help"), fallbackEnter))
            .isSameInstanceAs(fallbackEnter)
    }
}
