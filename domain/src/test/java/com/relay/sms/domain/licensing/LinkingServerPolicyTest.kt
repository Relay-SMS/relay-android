/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class LinkingServerPolicyTest {

    @Test
    fun `free downgrade turns effective toggle off and stops hub server`() {
        assertThat(
            LinkingServerPolicy.effectiveEnabled(
                preferenceEnabled = true,
                isPro = false,
            ),
        ).isFalse()
        assertThat(
            LinkingServerPolicy.shouldRun(
                isHub = true,
                preferenceEnabled = true,
                isPro = false,
            ),
        ).isFalse()
    }

    @Test
    fun `re-upgrade restores only a previously enabled server`() {
        assertThat(
            LinkingServerPolicy.shouldRun(
                isHub = true,
                preferenceEnabled = true,
                isPro = true,
            ),
        ).isTrue()
        assertThat(
            LinkingServerPolicy.shouldRun(
                isHub = true,
                preferenceEnabled = false,
                isPro = true,
            ),
        ).isFalse()
    }

    @Test
    fun `client mode never serves even with pro and preference on`() {
        assertThat(
            LinkingServerPolicy.shouldRun(
                isHub = false,
                preferenceEnabled = true,
                isPro = true,
            ),
        ).isFalse()
    }
}
