/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-22 — Back from Safety call / Emergency threw her to
 * the main Settings landing, two levels up instead of one, because the
 * open section was plain `remember` state and died when the third-level
 * screen opened. The section is saveable now; these pins cover the
 * saver round-trip every section relies on.
 */
class SettingsNavigationStateTest {

    @Test
    fun `every section name restores to that section`() {
        // The saver stores the section name (empty for the landing);
        // restore is the half that can go wrong across builds.
        for (section in SettingsSection.entries) {
            assertThat(settingsSectionSaver.restore(section.name)).isEqualTo(section)
        }
        assertThat(settingsSectionSaver.restore("")).isNull()
    }

    @Test
    fun `an unknown saved name restores to the landing instead of crashing`() {
        assertThat(settingsSectionFromSavedName("REMOVED_SECTION")).isNull()
        assertThat(settingsSectionFromSavedName(null)).isNull()
        assertThat(settingsSectionFromSavedName("")).isNull()
    }

    @Test
    fun `security and privacy is the section safety and emergency return to`() {
        // The exact reported path: Settings → Security & privacy →
        // Safety call / Emergency → Back must land back on Security &
        // privacy, not the landing.
        assertThat(settingsSectionSaver.restore(SettingsSection.SECURITY_PRIVACY.name))
            .isEqualTo(SettingsSection.SECURITY_PRIVACY)
    }
}
