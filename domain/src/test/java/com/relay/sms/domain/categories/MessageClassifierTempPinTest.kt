/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.categories

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Temp-PIN follow-up (2026-12-05) — the reported Verizon sample filed
 * Promotional: "temp PIN" was not an OTP code word and the 4-digit PIN
 * is embedded in a longer message, so the sender fallback (short code /
 * alphanumeric label) filed it. A temp/temporary/one-time PIN with
 * validity or current-call wording is a one-time code and must win over
 * that fallback, while an ordinary PIN mention and temp-PIN marketing
 * must not be pulled into OTP.
 */
class MessageClassifierTempPinTest {

    private val regularNumber = PhoneAddress.of("+15551234567")
    private val shortCode = PhoneAddress.of("12345")
    private val alphanumeric = PhoneAddress.of("VerizonMsg")

    // The exact reported sample.
    private val verizonTempPin =
        "Verizon Msg: Your temp PIN is 3063 & is only valid during your " +
            "current call w/us. Safeguarding may allow agent access to " +
            "mobile data/insights if applicable."

    @Test fun `verizon temp pin sample is otp from a short code`() {
        assertThat(
            MessageClassifier.classify(verizonTempPin, shortCode, isContact = false, isGroup = false),
        ).isEqualTo(MessageCategory.OTP)
    }

    @Test fun `verizon temp pin sample is otp from an alphanumeric sender`() {
        assertThat(
            MessageClassifier.classify(
                verizonTempPin,
                alphanumeric,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.OTP)
    }

    @Test fun `verizon temp pin sample is otp from a regular number`() {
        assertThat(
            MessageClassifier.classify(
                verizonTempPin,
                regularNumber,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.OTP)
    }

    @Test fun `temporary pin variants with validity wording are otp`() {
        for (body in listOf(
            "Your temporary PIN is 123456. It expires in 10 minutes.",
            "One-time PIN: 4321, valid for 5 minutes.",
            "654321 is your temp PIN for this call.",
        )) {
            assertThat(
                MessageClassifier.classify(body, shortCode, isContact = false, isGroup = false),
            ).isEqualTo(MessageCategory.OTP)
        }
    }

    @Test fun `ordinary pin mention stays promotional on the sender`() {
        assertThat(
            MessageClassifier.classify(
                body = "Verizon Msg: Never share your PIN 1234 with anyone.",
                sender = alphanumeric,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `temp pin marketing stays promotional`() {
        assertThat(
            MessageClassifier.classify(
                body = "Use temp PIN 1234 to get 20% off today. Reply STOP to end.",
                sender = shortCode,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `personal pin mention stays personal`() {
        assertThat(
            MessageClassifier.classify(
                body = "My PIN is 1234, do not forget it",
                sender = regularNumber,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PERSONAL)
    }
}
