/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 72 made the bottom menu a tab bar (the round-64/71
 * content gates were the two bugs: the Vault tab dropped
 * Scheduled, the Scheduled tab hid the menu). Kristin
 * 2026-12-13: Vault and Scheduled are opt-in tabs, hidden by
 * default, each enabled by its Appearance toggle. Content
 * still never gates an enabled tab.
 */
class BottomMenuDestinationsTest {

    @Test
    fun `both toggles off on Messages - Messages only, no bar`() {
        assertThat(
            bottomMenuDestinations(showVaultTab = false, showScheduledTab = false),
        ).containsExactly(BottomMenuDestination.MESSAGES)
    }

    @Test
    fun `each toggle brings back only its own tab`() {
        assertThat(
            bottomMenuDestinations(showVaultTab = true, showScheduledTab = false),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.VAULT,
        ).inOrder()
        assertThat(
            bottomMenuDestinations(showVaultTab = false, showScheduledTab = true),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.SCHEDULED,
        ).inOrder()
    }

    @Test
    fun `both toggles on - all three tabs in order`() {
        assertThat(
            bottomMenuDestinations(showVaultTab = true, showScheduledTab = true),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.VAULT,
            BottomMenuDestination.SCHEDULED,
        ).inOrder()
    }

    @Test
    fun `the selected tab renders even with its toggle off`() {
        // Standing in the Vault (reached without its tab): the
        // bar is the way back, so Vault stays selected-visible.
        assertThat(
            bottomMenuDestinations(
                showVaultTab = false,
                showScheduledTab = false,
                selected = BottomMenuDestination.VAULT,
            ),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.VAULT,
        ).inOrder()
        assertThat(
            bottomMenuDestinations(
                showVaultTab = false,
                showScheduledTab = false,
                selected = BottomMenuDestination.SCHEDULED,
            ),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.SCHEDULED,
        ).inOrder()
    }
}
