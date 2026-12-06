/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.DeviceMode
import org.junit.jupiter.api.Test

/**
 * Onboarding permissions — the first-start sequence order:
 * default SMS -> core bundle once -> import behind setup ->
 * explained contacts -> resolution -> notifications once -> list.
 * Denials resolve their step and are never re-asked; existing
 * users (setup completed) and the splash phase are never gated;
 * client mode only asks notifications once.
 */
class OnboardingSetupGateTest {

    private fun step(
        mode: DeviceMode = DeviceMode.HUB,
        setupCompleted: Boolean = false,
        splashShown: Boolean = true,
        isDefaultSmsApp: Boolean = false,
        coreSmsGranted: Boolean = false,
        coreSmsAsked: Boolean = false,
        importSettled: Boolean = false,
        contactsGranted: Boolean = false,
        contactsResolved: Boolean = false,
        notificationsOk: Boolean = false,
        notificationsAsked: Boolean = false,
    ): OnboardingStep = onboardingStep(
        mode = mode,
        setupCompleted = setupCompleted,
        splashShown = splashShown,
        isDefaultSmsApp = isDefaultSmsApp,
        coreSmsGranted = coreSmsGranted,
        coreSmsAsked = coreSmsAsked,
        importSettled = importSettled,
        contactsGranted = contactsGranted,
        contactsResolved = contactsResolved,
        notificationsGrantedOrNotNeeded = notificationsOk,
        notificationsAsked = notificationsAsked,
    )

    @Test
    fun `hub sequence walks every step in order`() {
        assertThat(step()).isEqualTo(OnboardingStep.DefaultSms)
        assertThat(step(isDefaultSmsApp = true)).isEqualTo(OnboardingStep.CoreSms)
        assertThat(
            step(isDefaultSmsApp = true, coreSmsGranted = true),
        ).isEqualTo(OnboardingStep.Importing)
        assertThat(
            step(isDefaultSmsApp = true, coreSmsGranted = true, importSettled = true),
        ).isEqualTo(OnboardingStep.Contacts)
        assertThat(
            step(
                isDefaultSmsApp = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsGranted = true,
            ),
        ).isEqualTo(OnboardingStep.ResolvingContacts)
        assertThat(
            step(
                isDefaultSmsApp = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsResolved = true,
            ),
        ).isEqualTo(OnboardingStep.Notifications)
        assertThat(
            step(
                isDefaultSmsApp = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsResolved = true,
                notificationsAsked = true,
            ),
        ).isEqualTo(OnboardingStep.Done)
    }

    @Test
    fun `denials resolve and never re-ask`() {
        // Core denied once: proceed to import, never CoreSms again.
        assertThat(
            step(isDefaultSmsApp = true, coreSmsAsked = true),
        ).isEqualTo(OnboardingStep.Importing)
        // Contacts denied/skipped: notifications, then done.
        assertThat(
            step(
                isDefaultSmsApp = true,
                coreSmsAsked = true,
                importSettled = true,
                contactsResolved = true,
                notificationsOk = true,
            ),
        ).isEqualTo(OnboardingStep.Done)
    }

    @Test
    fun `existing users and splash phase are never gated`() {
        assertThat(step(setupCompleted = true)).isEqualTo(OnboardingStep.Done)
        assertThat(step(splashShown = false)).isEqualTo(OnboardingStep.Done)
    }

    @Test
    fun `client mode asks notifications once only`() {
        assertThat(step(mode = DeviceMode.CLIENT))
            .isEqualTo(OnboardingStep.Notifications)
        assertThat(step(mode = DeviceMode.CLIENT, notificationsAsked = true))
            .isEqualTo(OnboardingStep.Done)
        assertThat(step(mode = DeviceMode.CLIENT, notificationsOk = true))
            .isEqualTo(OnboardingStep.Done)
    }
}
