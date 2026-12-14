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
 * 2026-12-13: one Appearance toggle shows Vault and
 * Scheduled even while empty; non-empty auto-shows (Pro
 * individually, Free both together).
 */
class BottomMenuDestinationsTest {

    @Test
    fun `neither tab showing on Messages - Messages only, no bar`() {
        assertThat(
            bottomMenuDestinations(showVaultTab = false, showScheduledTab = false),
        ).containsExactly(BottomMenuDestination.MESSAGES)
    }

    @Test
    fun `each visibility flag brings back only its own tab`() {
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
    fun `both tabs showing - all three tabs in order`() {
        assertThat(
            bottomMenuDestinations(showVaultTab = true, showScheduledTab = true),
        ).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.VAULT,
            BottomMenuDestination.SCHEDULED,
        ).inOrder()
    }

    @Test
    fun `the selected tab renders even when not showing`() {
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

    @Test
    fun `visibility - toggle on shows both even when empty`() {
        assertThat(
            vaultScheduledTabVisibility(
                showWhenEmpty = true,
                vaultHasContent = false,
                scheduledHasContent = false,
                isPro = false,
            ),
        ).isEqualTo(true to true)
    }

    @Test
    fun `visibility - both empty and toggle off hides both`() {
        for (isPro in listOf(false, true)) {
            assertThat(
                vaultScheduledTabVisibility(
                    showWhenEmpty = false,
                    vaultHasContent = false,
                    scheduledHasContent = false,
                    isPro = isPro,
                ),
            ).isEqualTo(false to false)
        }
    }

    @Test
    fun `visibility - Pro shows each non-empty tab individually`() {
        assertThat(
            vaultScheduledTabVisibility(
                showWhenEmpty = false,
                vaultHasContent = false,
                scheduledHasContent = true,
                isPro = true,
            ),
        ).isEqualTo(false to true)
        assertThat(
            vaultScheduledTabVisibility(
                showWhenEmpty = false,
                vaultHasContent = true,
                scheduledHasContent = false,
                isPro = true,
            ),
        ).isEqualTo(true to false)
    }

    @Test
    fun `visibility - Free scheduling shows Scheduled and Vault`() {
        assertThat(
            vaultScheduledTabVisibility(
                showWhenEmpty = false,
                vaultHasContent = false,
                scheduledHasContent = true,
                isPro = false,
            ),
        ).isEqualTo(true to true)
        // Existing Vault content on Free likewise shows both.
        assertThat(
            vaultScheduledTabVisibility(
                showWhenEmpty = false,
                vaultHasContent = true,
                scheduledHasContent = false,
                isPro = false,
            ),
        ).isEqualTo(true to true)
    }
}
