package com.relay.sms.ui.components

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test

/**
 * Round 71 — "Scheduled" moved from the overflow menu to the bottom
 * menu: the rendered bar shows the Scheduled item only while a
 * scheduled message exists, the Vault item only while the Vault has
 * content, and tapping Scheduled reports the SCHEDULED destination
 * (the conversation list maps it to the ScheduledMessages screen).
 *
 * The bar's own visibility rule (either content source suffices;
 * hidden in a panic-decoy session and in the archived list) lives in
 * the conversation list, not in this component, and is pinned by
 * `ConversationsBottomBarTest` — this file pins what the component
 * itself renders.
 */
class RelayBottomMenuTest {

    @get:Rule val compose = createComposeRule()

    private var selected: BottomMenuDestination? = null

    private fun setUp(vaultHasContent: Boolean, hasScheduledMessages: Boolean) {
        selected = null
        compose.setContent {
            RelayBottomMenu(
                selected = BottomMenuDestination.MESSAGES,
                onSelect = { selected = it },
                vaultHasContent = vaultHasContent,
                hasScheduledMessages = hasScheduledMessages,
            )
        }
    }

    @Test
    fun scheduledItemShowsOnlyWhenScheduledMessagesExist() {
        setUp(vaultHasContent = false, hasScheduledMessages = true)
        compose.onNodeWithText("Scheduled").assertIsDisplayed()
    }

    @Test
    fun scheduledItemHidesWhenNoScheduledMessageExists() {
        setUp(vaultHasContent = true, hasScheduledMessages = false)
        compose.onNodeWithText("Scheduled").assertDoesNotExist()
    }

    @Test
    fun vaultItemHidesWhenVaultIsEmpty() {
        setUp(vaultHasContent = false, hasScheduledMessages = true)
        compose.onNodeWithText("Vault").assertDoesNotExist()
        compose.onNodeWithText("Messages").assertIsDisplayed()
    }

    @Test
    fun vaultItemShowsWhenVaultHasContent() {
        setUp(vaultHasContent = true, hasScheduledMessages = false)
        compose.onNodeWithText("Vault").assertIsDisplayed()
    }

    @Test
    fun tappingScheduledReportsScheduledDestination() {
        setUp(vaultHasContent = false, hasScheduledMessages = true)
        compose.onNodeWithText("Scheduled").performClick()
        assertThat(selected).isEqualTo(BottomMenuDestination.SCHEDULED)
    }

    @Test
    fun tappingVaultReportsVaultDestination() {
        setUp(vaultHasContent = true, hasScheduledMessages = false)
        compose.onNodeWithText("Vault").performClick()
        assertThat(selected).isEqualTo(BottomMenuDestination.VAULT)
    }
}
