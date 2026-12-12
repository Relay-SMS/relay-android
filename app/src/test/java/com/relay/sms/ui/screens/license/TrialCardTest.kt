/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.licensing.TRIAL_LENGTH_MS
import org.junit.jupiter.api.Test

/** The trial card's days-left and progress maths. */
class TrialCardTest {

    private val day = 24L * 60L * 60L * 1000L

    @Test fun `days left rounds up and floors at zero`() {
        assertThat(trialDaysLeft(7 * day, 0L)).isEqualTo(7)
        assertThat(trialDaysLeft(7 * day, day + 1)).isEqualTo(6)
        assertThat(trialDaysLeft(7 * day, 7 * day)).isEqualTo(0)
        assertThat(trialDaysLeft(null, 0L)).isEqualTo(0)
    }

    @Test fun `progress is the elapsed fraction`() {
        assertThat(trialProgress(TRIAL_LENGTH_MS, 0L)).isEqualTo(0f)
        assertThat(trialProgress(TRIAL_LENGTH_MS, TRIAL_LENGTH_MS / 2)).isEqualTo(0.5f)
        assertThat(trialProgress(TRIAL_LENGTH_MS, TRIAL_LENGTH_MS)).isEqualTo(1f)
        assertThat(trialProgress(null, 0L)).isEqualTo(0f)
    }
}
