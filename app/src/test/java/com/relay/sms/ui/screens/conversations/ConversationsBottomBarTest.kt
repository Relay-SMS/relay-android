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
 * Round 72 — the bottom menu is a tab bar now: it shows on every
 * top-level screen (no content gate anymore — an empty Vault or no
 * scheduled message still shows all three tabs), and a tap
 * navigates to its tab, Messages included.
 */
class ConversationsBottomBarTest {

    @Test
    fun `menu shows on the main list`() {
        assertThat(bottomMenuVisible(archived = false, isPanicDecoy = false)).isTrue()
    }

    @Test
    fun `menu stays hidden in a panic-decoy session`() {
        assertThat(bottomMenuVisible(archived = false, isPanicDecoy = true)).isFalse()
    }

    @Test
    fun `menu stays hidden in the archived list`() {
        assertThat(bottomMenuVisible(archived = true, isPanicDecoy = false)).isFalse()
    }

    @Test
    fun `tapping messages opens the messages list and nothing else`() {
        var messagesOpened = false
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.MESSAGES,
            onOpenMessages = { messagesOpened = true },
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(messagesOpened).isTrue()
        assertThat(vaultOpened).isFalse()
        assertThat(scheduledOpened).isFalse()
    }

    @Test
    fun `tapping scheduled opens the scheduled-messages screen`() {
        var messagesOpened = false
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.SCHEDULED,
            onOpenMessages = { messagesOpened = true },
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(scheduledOpened).isTrue()
        assertThat(messagesOpened).isFalse()
        assertThat(vaultOpened).isFalse()
    }

    @Test
    fun `tapping vault opens the vault and not scheduled`() {
        var messagesOpened = false
        var vaultOpened = false
        var scheduledOpened = false
        bottomMenuSelectAction(
            BottomMenuDestination.VAULT,
            onOpenMessages = { messagesOpened = true },
            onOpenVault = { vaultOpened = true },
            onOpenScheduledMessages = { scheduledOpened = true },
        )
        assertThat(vaultOpened).isTrue()
        assertThat(messagesOpened).isFalse()
        assertThat(scheduledOpened).isFalse()
    }
}
