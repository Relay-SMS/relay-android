package com.relay.sms.ui.components

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test

/**
 * Round 72 — the bottom menu is a tab bar now: Messages, Vault and
 * Scheduled render at all times on every top-level screen (the
 * round-64/71 content gates are gone), and tapping one reports its
 * destination (the caller maps it to the tab navigation).
 *
 * The bar's own visibility rule (hidden in a panic-decoy session
 * and in the archived list) lives in the callers, not in this
 * component, and is pinned by `ConversationsBottomBarTest` — this
 * file pins what the component itself renders.
 */
class RelayBottomMenuTest {

    @get:Rule val compose = createComposeRule()

    private var selected: BottomMenuDestination? = null

    private fun setUp() {
        selected = null
        compose.setContent {
            RelayBottomMenu(
                selected = BottomMenuDestination.MESSAGES,
                onSelect = { selected = it },
            )
        }
    }

    @Test
    fun allThreeItemsAlwaysShow() {
        setUp()
        compose.onNodeWithText("Messages").assertIsDisplayed()
        compose.onNodeWithText("Vault").assertIsDisplayed()
        compose.onNodeWithText("Scheduled").assertIsDisplayed()
    }

    @Test
    fun tappingScheduledReportsScheduledDestination() {
        setUp()
        compose.onNodeWithText("Scheduled").performClick()
        assertThat(selected).isEqualTo(BottomMenuDestination.SCHEDULED)
    }

    @Test
    fun tappingVaultReportsVaultDestination() {
        setUp()
        compose.onNodeWithText("Vault").performClick()
        assertThat(selected).isEqualTo(BottomMenuDestination.VAULT)
    }

    @Test
    fun tappingMessagesReportsMessagesDestination() {
        setUp()
        compose.onNodeWithText("Messages").performClick()
        assertThat(selected).isEqualTo(BottomMenuDestination.MESSAGES)
    }
}
