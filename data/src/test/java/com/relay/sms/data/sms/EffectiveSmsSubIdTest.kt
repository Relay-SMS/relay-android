/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.sms

import android.telephony.SubscriptionManager
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * INVALID_SUBSCRIPTION_ID means "no subscription chosen",
 * exactly like null: -1 must never reach
 * `createForSubscriptionId`, which binds the manager to an
 * invalid subscription (the direct-extras offer rejections,
 * RESULT_NO_DEFAULT_SMS_APP, Kristin 2026-12-28).
 */
class EffectiveSmsSubIdTest {

    @Test
    fun `null and invalid both mean system default`() {
        assertThat(effectiveSmsSubId(null)).isNull()
        assertThat(
            effectiveSmsSubId(SubscriptionManager.INVALID_SUBSCRIPTION_ID),
        ).isNull()
    }

    @Test
    fun `a chosen subscription passes through`() {
        assertThat(effectiveSmsSubId(7)).isEqualTo(7)
    }
}
