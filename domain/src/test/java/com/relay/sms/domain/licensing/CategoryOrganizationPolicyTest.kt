/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin, 2026-12-14 — organizing categories (built-in or
 * custom) is Pro; the built-in smart-filter tabs, the master
 * Show-categories toggle, mute, mark-all-read, delete-all and
 * the OTP retention stay Free, and delete-after-24-hours keeps
 * its grandfather rule.
 */
class CategoryOrganizationPolicyTest {

    @Test
    fun `organizing needs pro`() {
        assertThat(CategoryOrganizationPolicy.canOrganize(isPro = false))
            .isFalse()
        assertThat(CategoryOrganizationPolicy.canOrganize(isPro = true))
            .isTrue()
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.ORGANIZE,
                isPro = false,
            ),
        ).isFalse()
    }

    @Test
    fun `tabs and the master toggle stay free`() {
        for (action in listOf(
            CategoryAction.SELECT_TAB,
            CategoryAction.TOGGLE_SHOW_CATEGORIES,
        )) {
            assertThat(
                CategoryOrganizationPolicy.canUse(action, isPro = false),
            ).isTrue()
            assertThat(
                CategoryOrganizationPolicy.canUse(action, isPro = true),
            ).isTrue()
        }
    }

    @Test
    fun `mute mark-read delete-all and otp retention stay free`() {
        for (action in listOf(
            CategoryAction.MUTE,
            CategoryAction.MARK_ALL_READ,
            CategoryAction.DELETE_ALL_MESSAGES,
            CategoryAction.SET_OTP_RETENTION,
        )) {
            assertThat(
                CategoryOrganizationPolicy.canUse(action, isPro = false),
            ).isTrue()
        }
    }

    @Test
    fun `auto-delete is pro to enable and grandfathered to disable`() {
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.TOGGLE_AUTO_DELETE_24H,
                isPro = false,
                autoDeleteCurrentlyEnabled = false,
            ),
        ).isFalse()
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.TOGGLE_AUTO_DELETE_24H,
                isPro = false,
                autoDeleteCurrentlyEnabled = true,
            ),
        ).isTrue()
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.TOGGLE_AUTO_DELETE_24H,
                isPro = true,
                autoDeleteCurrentlyEnabled = false,
            ),
        ).isTrue()
    }

    @Test
    fun `custom filters are pro to author and free to delete`() {
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.AUTHOR_CUSTOM_FILTER,
                isPro = false,
            ),
        ).isFalse()
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.AUTHOR_CUSTOM_FILTER,
                isPro = true,
            ),
        ).isTrue()
        assertThat(
            CategoryOrganizationPolicy.canUse(
                CategoryAction.DELETE_CUSTOM_FILTER,
                isPro = false,
            ),
        ).isTrue()
    }
}
