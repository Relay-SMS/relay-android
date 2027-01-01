/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.lostphone

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.MapsProvider
import org.junit.jupiter.api.Test

/** Lost Phone setup maps prompt gate (Kristin, 2026-12-31). */
class LostPhoneMapsPromptTest {

    private fun prompt(
        loaded: Boolean = true,
        canEdit: Boolean = true,
        phraseSet: Boolean = false,
        provider: MapsProvider = MapsProvider.SYSTEM_DEFAULT,
        asked: Boolean = false,
    ) = shouldPromptLostPhoneMaps(
        loaded,
        canEdit,
        phraseSet,
        provider,
        asked,
    )

    @Test
    fun `prompts once at setup when never asked`() {
        assertThat(prompt()).isTrue()
    }

    @Test
    fun `never prompts after asked or chosen`() {
        assertThat(prompt(asked = true)).isFalse()
        for (provider in MapsProvider.entries) {
            if (provider != MapsProvider.SYSTEM_DEFAULT) {
                assertThat(prompt(provider = provider)).isFalse()
            }
        }
    }

    @Test
    fun `free client already set up and pre-hydration never prompt`() {
        assertThat(prompt(canEdit = false)).isFalse()
        assertThat(prompt(phraseSet = true)).isFalse()
        assertThat(prompt(loaded = false)).isFalse()
    }
}
