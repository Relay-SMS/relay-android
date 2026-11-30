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
 * Round 71 — "Scheduled" moved from the overflow menu to the bottom
 * menu: which destinations the menu renders, and in which order.
 * Messages always; Vault only while the Vault has content;
 * Scheduled only while a scheduled message exists.
 */
class BottomMenuDestinationsTest {

    @Test
    fun `messages always renders`() {
        assertThat(bottomMenuDestinations(vaultHasContent = false, hasScheduledMessages = false))
            .containsExactly(BottomMenuDestination.MESSAGES)
    }

    @Test
    fun `vault renders only when the vault has content`() {
        assertThat(bottomMenuDestinations(vaultHasContent = true, hasScheduledMessages = false))
            .containsExactly(BottomMenuDestination.MESSAGES, BottomMenuDestination.VAULT)
        assertThat(bottomMenuDestinations(vaultHasContent = false, hasScheduledMessages = false))
            .doesNotContain(BottomMenuDestination.VAULT)
    }

    @Test
    fun `scheduled renders only when a scheduled message exists`() {
        assertThat(bottomMenuDestinations(vaultHasContent = false, hasScheduledMessages = true))
            .containsExactly(BottomMenuDestination.MESSAGES, BottomMenuDestination.SCHEDULED)
        assertThat(bottomMenuDestinations(vaultHasContent = false, hasScheduledMessages = false))
            .doesNotContain(BottomMenuDestination.SCHEDULED)
    }

    @Test
    fun `order is messages vault scheduled`() {
        assertThat(bottomMenuDestinations(vaultHasContent = true, hasScheduledMessages = true))
            .containsExactly(
                BottomMenuDestination.MESSAGES,
                BottomMenuDestination.VAULT,
                BottomMenuDestination.SCHEDULED,
            )
            .inOrder()
    }

    @Test
    fun `scheduled alone still shows without vault content`() {
        assertThat(bottomMenuDestinations(vaultHasContent = false, hasScheduledMessages = true))
            .containsExactly(BottomMenuDestination.MESSAGES, BottomMenuDestination.SCHEDULED)
    }
}
