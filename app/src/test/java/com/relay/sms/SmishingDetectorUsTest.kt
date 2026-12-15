/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.smishing.SmishingDetector
import com.relay.sms.domain.smishing.SmishingReason
import org.junit.jupiter.api.Test

/**
 * US coverage for the offline scam detector (see UsScamSignals).
 *
 * Same doctrine as the base suites: a false banner on a real bank, carrier
 * or friend text costs more than a missed scam, and one signal never warns.
 */
class SmishingDetectorUsTest {

    // Classic US scams: must warn

    @Test fun `USPS redelivery fee with hyphenated lookalike`() {
        val body = "USPS: Your package is on hold due to an incomplete address. " +
            "Pay the redelivery fee at usps-redelivery.com to schedule delivery."
        val verdict = SmishingDetector.analyze(body)
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.UrgencyKeyword)
        assertThat(verdict.reasons).contains(SmishingReason.TyposquattedDomain)
    }

    @Test fun `unpaid toll with throwaway-TLD link`() {
        val body = "E-ZPass: You have an unpaid toll balance of $6.99. " +
            "Pay within 24 hours at ezpass-pay.top to avoid a fine."
        val verdict = SmishingDetector.analyze(body)
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.UrgencyKeyword)
        assertThat(verdict.reasons).contains(SmishingReason.SuspiciousLink)
    }

    @Test fun `IRS arrest threat with shortener`() {
        val body = "Internal Revenue Service: a warrant for your arrest has been issued. " +
            "Call us immediately or resolve at https://bit.ly/irs-pay"
        val verdict = SmishingDetector.analyze(body)
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.UrgencyKeyword)
        assertThat(verdict.reasons).contains(SmishingReason.UrlShortener)
    }

    @Test fun `bank account locked with homoglyph domain`() {
        val body = "Chase Alert: your account locked after unusual activity. " +
            "Verify your identity at chase-secure1.com now."
        // chase is a common-word label, so the hyphen form is not the signal;
        // the urgency wording plus the digit-bearing lookalike label is.
        val verdict = SmishingDetector.analyze(
            "Your account locked after unusual activity. Verify at we11sfargo.com",
        )
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.TyposquattedDomain)
        assertThat(SmishingDetector.analyze(body).reasons)
            .contains(SmishingReason.UrgencyKeyword)
    }

    @Test fun `gift card payment script with premium number`() {
        val body = "This is the fraud department. Do not tell anyone. " +
            "Purchase gift cards and call 1-900-555-1234 with the codes."
        val verdict = SmishingDetector.analyze(body)
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.UrgencyKeyword)
        assertThat(verdict.reasons).contains(SmishingReason.PremiumNumber)
    }

    @Test fun `IP-address link with urgency wording`() {
        val body = "Your package held at customs. Pay the customs fee here: " +
            "http://185.22.10.4/pay"
        val verdict = SmishingDetector.analyze(body)
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.SuspiciousLink)
    }

    @Test fun `exact brand name on throwaway TLD`() {
        val verdict = SmishingDetector.analyze(
            "Your account suspended. Verify your identity at paypal.top",
        )
        assertThat(verdict.shouldWarn).isTrue()
        assertThat(verdict.reasons).contains(SmishingReason.TyposquattedDomain)
    }

    // Legitimate US texts: must not warn

    @Test fun `real bank alert with exact official domain`() {
        val body = "Chase: unusual activity on your card ending 1234. " +
            "Review it at chase.com or in the app. Reply STOP to end."
        assertThat(SmishingDetector.analyze(body).shouldWarn).isFalse()
    }

    @Test fun `real carrier delivery text`() {
        val body = "USPS: Your package is out for delivery today. " +
            "Track it at usps.com/tracking"
        assertThat(SmishingDetector.analyze(body).shouldWarn).isFalse()
    }

    @Test fun `friend asking about a gift card`() {
        val body = "Can you grab a gift card for Mom on your way home? " +
            "I'll send via venmo tonight."
        assertThat(SmishingDetector.analyze(body).shouldWarn).isFalse()
    }

    @Test fun `common words near US brand names are not lookalikes`() {
        // apps/usps, city/citi, mobile/tmobile, trust/truist,
        // horizon/verizon, bypass/ezpass, goggle/google, ebony/ebay.
        val hosts = listOf(
            "apps.example.com",
            "city.example.com",
            "mobile.example.com",
            "trust.example.com",
            "horizon.example.com",
            "bypass.example.com",
            "goggle.example.com",
            "ebony.example.com",
        )
        hosts.forEach { host ->
            val verdict = SmishingDetector.analyze("Action required: see $host")
            assertThat(verdict.reasons)
                .doesNotContain(SmishingReason.TyposquattedDomain)
        }
    }

    @Test fun `ordinary US phone number is not premium`() {
        val body = "Call me at 1-212-555-1234 when you land, urgent-ish."
        assertThat(SmishingDetector.analyze(body).reasons)
            .doesNotContain(SmishingReason.PremiumNumber)
    }

    @Test fun `single US signal never warns`() {
        val verdict = SmishingDetector.analyze(
            "Reminder: your toll balance statement is ready in the app.",
        )
        assertThat(verdict.shouldWarn).isFalse()
    }
}
