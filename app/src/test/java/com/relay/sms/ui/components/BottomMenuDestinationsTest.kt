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
 * Round 72 — the bottom menu is a tab bar now: Messages, Vault and
 * Scheduled render at all times on every top-level screen. The
 * round-64/71 content gates are gone (they were the two bugs: the
 * Vault tab dropped Scheduled, the Scheduled tab hid the menu).
 */
class BottomMenuDestinationsTest {

    @Test
    fun `all three destinations always render`() {
        assertThat(bottomMenuDestinations()).containsExactly(
            BottomMenuDestination.MESSAGES,
            BottomMenuDestination.VAULT,
            BottomMenuDestination.SCHEDULED,
        ).inOrder()
    }

    @Test
    fun `destinations do not depend on content`() {
        // No parameters anymore: an empty Vault and no scheduled
        // message still yield all three tabs.
        assertThat(bottomMenuDestinations()).hasSize(3)
    }
}
