/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.splash

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-25 — the static loading logo shows only on
 * normal opens: while loading AND onboarding complete AND the
 * first-open intro already shown. Before/during onboarding the
 * loading screen stays a plain background, so no static mark sits
 * in front of the smaller onboarding Lottie/steps.
 *
 * Pure Kotlin, no coroutines — block bodies, so every assertion
 * ends the test with a void statement (JUnit silently skips a
 * `@Test` whose body returns a value).
 */
class LoadingLogoTest {

    @Test
    fun `logo while loading on a normal open after onboarding`() {
        assertThat(
            shouldShowLoadingLogo(
                isLoading = true,
                onboardingCompleted = true,
                splashAlreadyShown = true,
            ),
        ).isTrue()
    }

    @Test
    fun `no logo while loading before onboarding is complete`() {
        assertThat(
            shouldShowLoadingLogo(
                isLoading = true,
                onboardingCompleted = false,
                splashAlreadyShown = true,
            ),
        ).isFalse()
    }

    @Test
    fun `no logo while loading on first open`() {
        assertThat(
            shouldShowLoadingLogo(
                isLoading = true,
                onboardingCompleted = false,
                splashAlreadyShown = false,
            ),
        ).isFalse()
    }

    @Test
    fun `no logo in front of the intro even if onboarding flag is set`() {
        assertThat(
            shouldShowLoadingLogo(
                isLoading = true,
                onboardingCompleted = true,
                splashAlreadyShown = false,
            ),
        ).isFalse()
    }

    @Test
    fun `no logo once loading finished`() {
        assertThat(
            shouldShowLoadingLogo(
                isLoading = false,
                onboardingCompleted = true,
                splashAlreadyShown = true,
            ),
        ).isFalse()
    }
}
