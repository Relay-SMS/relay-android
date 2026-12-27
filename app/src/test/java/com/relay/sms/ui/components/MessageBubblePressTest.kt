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
 * Kristin 2026-12-26 saw no motion difference tapping or long-pressing a
 * text bubble: the original feedback was a 2dp sink alone, hidden under
 * her finger. These pins keep the press amplitude visible — a 97% scale
 * moves the bubble's edges clear of the fingertip, plus a 3dp sink — so a
 * future tidy-up cannot quietly shrink it back to invisibility.
 */
class MessageBubblePressTest {

    @Test
    fun `bubble press scale is visibly below resting size`() {
        assertThat(BUBBLE_PRESS_SCALE).isEqualTo(0.97f)
    }

    @Test
    fun `bubble press sink exceeds the invisible original`() {
        assertThat(BUBBLE_PRESS_SINK_DP).isEqualTo(3)
    }
}
