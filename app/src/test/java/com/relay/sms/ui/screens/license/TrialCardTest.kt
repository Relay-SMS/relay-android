/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.PLAN_TRIAL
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

    @Test fun `cancelled countdown maths`() {
        assertThat(cancelledDaysLeft(12 * day, 0L)).isEqualTo(12)
        assertThat(cancelledDaysLeft(11 * day + 1, 0L)).isEqualTo(12)
        assertThat(cancelledDaysLeft(0L, 0L)).isEqualTo(0)
        assertThat(cancelledDaysLeft(null, 0L)).isEqualTo(0)
        assertThat(cancelledSubscriptionProgress(30 * day, 0L)).isEqualTo(0f)
        assertThat(cancelledSubscriptionProgress(15 * day, 0L)).isEqualTo(0.5f)
        assertThat(cancelledSubscriptionProgress(0L, 0L)).isEqualTo(1f)
        assertThat(cancelledSubscriptionProgress(null, 0L)).isEqualTo(0f)
    }

    @Test fun `renew button shows only for a cancelled paid period`() {
        val cancelled = Entitlement(
            pro = true,
            plan = "monthly",
            expiresAtMs = 30 * day,
            cancelAtPeriodEnd = true,
        )
        assertThat(showsRenewButton(cancelled)).isTrue()
        assertThat(
            showsRenewButton(cancelled.copy(plan = "annual")),
        ).isTrue()
        // Auto-renewing, lifetime, free, and a cancelled flag with
        // no expiry never show Renew.
        assertThat(
            showsRenewButton(cancelled.copy(cancelAtPeriodEnd = false)),
        ).isFalse()
        assertThat(
            showsRenewButton(cancelled.copy(expiresAtMs = null)),
        ).isFalse()
        assertThat(showsRenewButton(Entitlement(pro = true, plan = "lifetime")))
            .isFalse()
        assertThat(showsRenewButton(Entitlement())).isFalse()
    }

    @Test fun `manage account copy kind matches plan state`() {
        assertThat(ACCOUNT_LICENSES_URL)
            .isEqualTo("https://getrelaysms.com/account.html?tab=licenses")
        assertThat(
            manageAccountKind(Entitlement(pro = true, plan = "monthly", expiresAtMs = 1L)),
        ).isEqualTo(ManageAccountKind.SUBSCRIPTION)
        assertThat(
            manageAccountKind(Entitlement(pro = true, plan = "lifetime")),
        ).isEqualTo(ManageAccountKind.LIFETIME)
        assertThat(
            manageAccountKind(
                Entitlement(pro = true, source = EntitlementSource.TRIAL, plan = PLAN_TRIAL),
            ),
        ).isEqualTo(ManageAccountKind.TRIAL)
        assertThat(manageAccountKind(Entitlement()))
            .isEqualTo(ManageAccountKind.FREE)
        val monthly = Entitlement(pro = true, plan = "monthly", expiresAtMs = 1L)
        assertThat(manageAccountUrl(monthly, playInstalled = true))
            .isEqualTo(PLAY_SUBSCRIPTIONS_URL)
        assertThat(manageAccountUrl(monthly, playInstalled = false))
            .isEqualTo(ACCOUNT_LICENSES_URL)
        assertThat(
            manageAccountUrl(
                Entitlement(pro = true, plan = "lifetime"),
                playInstalled = true,
            ),
        ).isEqualTo(ACCOUNT_LICENSES_URL)
    }
}
