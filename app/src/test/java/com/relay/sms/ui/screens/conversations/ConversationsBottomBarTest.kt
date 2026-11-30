/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.ui.components.BottomMenuDestination
import com.relay.sms.ui.components.bottomMenuSelectAction
import com.relay.sms.ui.components.bottomMenuVisible
import org.junit.jupiter.api.Test

/**
 * Round 71 — "Scheduled" moved from the overflow menu to the bottom
 * menu: when the bar shows at all, and what a tap does.
 */
class ConversationsBottomBarTest {

    @Test
    fun `menu shows when only scheduled has content and vault is empty`() {
        assertThat(
            bottomMenuVisible(
                archived = false,
                vaultHasContent = false,
                hasScheduledMessages = true,
                isPanicDecoy = false,
            ),
        ).isTrue()
    }

    @Test
    fun `menu shows when only vault has content`() {
        assertThat(
            bottomMenuVisible(
                archived = false,
                vaultHasContent = true,
                hasScheduledMessages = false,
                isPanicDecoy = false,
            ),
        ).isTrue()
    }

    @Test
    fun `menu hides when neither vault nor scheduled has content`() {
        assertThat(
            bottomMenuVisible(
                archived = false,
                vaultHasContent = false,
                hasScheduledMessages = false,
                isPanicDecoy = false,
            ),
        ).isFalse()
    }

    @Test
    fun `menu stays hidden in a panic-decoy session even with content`() {
        assertThat(
            bottomMenuVisible(
                archived = false,
                vaultHasContent = true,
                hasScheduledMessages = true,
                isPanicDecoy = true,
            ),
        ).isFalse()
    }

    @Test
    fun `menu stays hidden in the archived list even with content`() {
        assertThat(
            bottomMenuVisible(
                archived = true,
                vaultHasContent = true,
                hasScheduledMessages = true,
                isPanicDecoy = false,
            ),
        ).isFalse()
    }

    @Test
    fun `tapping scheduled opens the scheduled-messages screen`() {
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.SCHEDULED,
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(scheduledOpened).isTrue()
        assertThat(vaultOpened).isFalse()
    }

    @Test
    fun `tapping vault opens the vault and not scheduled`() {
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.VAULT,
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(vaultOpened).isTrue()
        assertThat(scheduledOpened).isFalse()
    }

    @Test
    fun `tapping messages opens nothing`() {
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.MESSAGES,
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(vaultOpened).isFalse()
        assertThat(scheduledOpened).isFalse()
    }
}
