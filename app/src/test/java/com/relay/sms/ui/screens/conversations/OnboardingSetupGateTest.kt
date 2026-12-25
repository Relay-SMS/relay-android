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
 * Onboarding sequence order: step 1 default SMS -> step 2 import
 * prompt/progress (core bundle, contacts, resolution folded in) ->
 * reserved step 3 slot (notifications once) -> step 4 trial -> list.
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
        importStarted: Boolean = false,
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
        importStarted = importStarted,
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
        assertThat(step(isDefaultSmsApp = true)).isEqualTo(OnboardingStep.ImportPrompt)
        assertThat(
            step(isDefaultSmsApp = true, importStarted = true),
        ).isEqualTo(OnboardingStep.CoreSms)
        assertThat(
            step(isDefaultSmsApp = true, importStarted = true, coreSmsGranted = true),
        ).isEqualTo(OnboardingStep.Importing)
        assertThat(
            step(isDefaultSmsApp = true, importStarted = true, coreSmsGranted = true, importSettled = true),
        ).isEqualTo(OnboardingStep.Contacts)
        assertThat(
            step(
                isDefaultSmsApp = true,
                importStarted = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsGranted = true,
            ),
        ).isEqualTo(OnboardingStep.ResolvingContacts)
        assertThat(
            step(
                isDefaultSmsApp = true,
                importStarted = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsResolved = true,
            ),
        ).isEqualTo(OnboardingStep.ReservedStep3)
        assertThat(
            step(
                isDefaultSmsApp = true,
                importStarted = true,
                coreSmsGranted = true,
                importSettled = true,
                contactsResolved = true,
                notificationsAsked = true,
            ),
        ).isEqualTo(OnboardingStep.Trial)
    }

    @Test
    fun `denials resolve and never re-ask`() {
        // Core denied once: proceed to import, never CoreSms again.
        assertThat(
            step(isDefaultSmsApp = true, importStarted = true, coreSmsAsked = true),
        ).isEqualTo(OnboardingStep.Importing)
        // Contacts denied/skipped: trial, then done on Start messaging.
        assertThat(
            step(
                isDefaultSmsApp = true,
                importStarted = true,
                coreSmsAsked = true,
                importSettled = true,
                contactsResolved = true,
                notificationsOk = true,
            ),
        ).isEqualTo(OnboardingStep.Trial)
    }

    @Test
    fun `existing users and splash phase are never gated`() {
        assertThat(step(setupCompleted = true)).isEqualTo(OnboardingStep.Done)
        assertThat(step(splashShown = false)).isEqualTo(OnboardingStep.Done)
    }

    @Test
    fun `back arrow on decision steps only, step 1 returns to intro`() {
        // Available: the steps with a choice to revisit.
        assertThat(onboardingBackAvailable(OnboardingStep.DefaultSms)).isTrue()
        assertThat(onboardingBackAvailable(OnboardingStep.ImportPrompt)).isTrue()
        assertThat(onboardingBackAvailable(OnboardingStep.Contacts)).isTrue()
        assertThat(onboardingBackAvailable(OnboardingStep.Trial)).isTrue()
        // Unavailable: transient progress/prompt steps resolve alone.
        assertThat(onboardingBackAvailable(OnboardingStep.CoreSms)).isFalse()
        assertThat(onboardingBackAvailable(OnboardingStep.Importing)).isFalse()
        assertThat(onboardingBackAvailable(OnboardingStep.ResolvingContacts)).isFalse()
        assertThat(onboardingBackAvailable(OnboardingStep.ReservedStep3)).isFalse()
        assertThat(onboardingBackAvailable(OnboardingStep.Done)).isFalse()
        // Targets: null on step 1 means the intro.
        assertThat(onboardingPreviousStep(OnboardingStep.DefaultSms)).isNull()
        assertThat(onboardingPreviousStep(OnboardingStep.ImportPrompt))
            .isEqualTo(OnboardingStep.DefaultSms)
        assertThat(onboardingPreviousStep(OnboardingStep.Contacts))
            .isEqualTo(OnboardingStep.ImportPrompt)
        assertThat(onboardingPreviousStep(OnboardingStep.Trial))
            .isEqualTo(OnboardingStep.ImportPrompt)
    }

    @Test
    fun `client mode asks notifications once only`() {
        assertThat(step(mode = DeviceMode.CLIENT))
            .isEqualTo(OnboardingStep.ReservedStep3)
        assertThat(step(mode = DeviceMode.CLIENT, notificationsAsked = true))
            .isEqualTo(OnboardingStep.Done)
        assertThat(step(mode = DeviceMode.CLIENT, notificationsOk = true))
            .isEqualTo(OnboardingStep.Done)
    }
}
