/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.ui.components.DISAPPEARING_DURATIONS_MS
import com.relay.sms.ui.components.disappearingDurationLabelRes
import com.relay.sms.ui.components.disappearingWarningNeeded
import org.junit.jupiter.api.Test

/**
 * Disappearing messages — the picker durations, their labels, and
 * when turning a timer on needs the not-encrypted warning first.
 */
class DisappearingMessagesTest {

    @Test fun `durations are Off then 30s to 4 weeks in order`() {
        assertThat(DISAPPEARING_DURATIONS_MS).containsExactly(
            null,
            30_000L,
            60_000L,
            300_000L,
            1_800_000L,
            3_600_000L,
            21_600_000L,
            43_200_000L,
            86_400_000L,
            604_800_000L,
            2_419_200_000L,
        ).inOrder()
    }

    @Test fun `every offered duration has its own label`() {
        val labels = DISAPPEARING_DURATIONS_MS.map { disappearingDurationLabelRes(it) }
        assertThat(labels).containsNoDuplicates()
        assertThat(disappearingDurationLabelRes(null))
            .isEqualTo(R.string.details_disappearing_off)
        assertThat(disappearingDurationLabelRes(30_000L))
            .isEqualTo(R.string.details_disappearing_30_seconds)
        assertThat(disappearingDurationLabelRes(2_419_200_000L))
            .isEqualTo(R.string.details_disappearing_4_weeks)
    }

    @Test fun `an unoffered timer reads as the closest duration, never Off`() {
        assertThat(disappearingDurationLabelRes(45_000L))
            .isEqualTo(R.string.details_disappearing_30_seconds)
        assertThat(disappearingDurationLabelRes(172_800_000L))
            .isEqualTo(R.string.details_disappearing_1_day)
    }

    @Test fun `warning only when turning a timer on unencrypted`() {
        // Turning on, not encrypted: local deletion only — warn.
        assertThat(disappearingWarningNeeded(30_000L, encrypted = false)).isTrue()
        assertThat(disappearingWarningNeeded(2_419_200_000L, encrypted = false)).isTrue()
        // Turning on encrypted applies to both sides — no warning.
        assertThat(disappearingWarningNeeded(30_000L, encrypted = true)).isFalse()
        // Turning Off never warns, encrypted or not.
        assertThat(disappearingWarningNeeded(null, encrypted = false)).isFalse()
        assertThat(disappearingWarningNeeded(null, encrypted = true)).isFalse()
    }
}
