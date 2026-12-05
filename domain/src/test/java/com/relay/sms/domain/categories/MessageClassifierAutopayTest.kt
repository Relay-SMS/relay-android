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
 * Autopay follow-up (2026-12-05) — the reported Mint sample filed
 * Promotional: it carries no payment keyword the classifier knew
 * ("autopaid" was not one), so the sender fallback (short code /
 * alphanumeric label / toll-free line) filed it. A completed autopay
 * is a transaction and must win over that fallback, while carrier
 * marketing pitching a plan "with autopay" must stay Promotional —
 * bare "autopay" and bare "plan" are deliberately not signals.
 */
class MessageClassifierAutopayTest {

    private val regularNumber = PhoneAddress.of("+15551234567")
    private val shortCode = PhoneAddress.of("12345")
    private val alphanumeric = PhoneAddress.of("MintMobile")
    private val tollFree = PhoneAddress.of("+18335550123")

    // The exact reported sample.
    private val mintAutopaid =
        "Mint Mobile: Your Mint 12 Month 6GB plan has been successfully " +
            "autopaid until 11/04/27. Now get back to enjoying the no bill chill life."

    @Test fun `mint autopaid sample is transactions from a short code`() {
        assertThat(
            MessageClassifier.classify(mintAutopaid, shortCode, isContact = false, isGroup = false),
        ).isEqualTo(MessageCategory.TRANSACTIONS)
    }

    @Test fun `mint autopaid sample is transactions from an alphanumeric sender`() {
        assertThat(
            MessageClassifier.classify(mintAutopaid, alphanumeric, isContact = false, isGroup = false),
        ).isEqualTo(MessageCategory.TRANSACTIONS)
    }

    @Test fun `mint autopaid sample is transactions from a toll free line`() {
        assertThat(
            MessageClassifier.classify(mintAutopaid, tollFree, isContact = false, isGroup = false),
        ).isEqualTo(MessageCategory.TRANSACTIONS)
    }

    @Test fun `mint autopaid sample is transactions from a regular number`() {
        assertThat(
            MessageClassifier.classify(mintAutopaid, regularNumber, isContact = false, isGroup = false),
        ).isEqualTo(MessageCategory.TRANSACTIONS)
    }

    @Test fun `mint marketing plan pitch with autopay stays promotional`() {
        // The counterexample: same carrier, same plan words, but a pitch —
        // bare "autopay"/"plan" must not pull it into Transactions.
        assertThat(
            MessageClassifier.classify(
                body = "Mint Mobile: Switch today and get 50% off a 12 Month 6GB plan " +
                    "with autopay. Limited time offer, reply STOP to end.",
                sender = alphanumeric,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `mint marketing without promo keywords stays promotional on the sender`() {
        assertThat(
            MessageClassifier.classify(
                body = "Mint Mobile: Our 12 Month plan with autopay is just \$15/mo. Switch today!",
                sender = shortCode,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `completed autopay variants are transactions`() {
        for (body in listOf(
            "Your autopay was successful. Thank you!",
            "Autopayment received for your account.",
            "Your plan renewed until 11/04/27.",
            "Your subscription renewed. Enjoy!",
        )) {
            assertThat(
                MessageClassifier.classify(body, shortCode, isContact = false, isGroup = false),
            ).isEqualTo(MessageCategory.TRANSACTIONS)
        }
    }

    @Test fun `personal autopay mention stays personal`() {
        // Bare "paid", "autopay" and "plan" are ordinary personal words.
        assertThat(
            MessageClassifier.classify(
                body = "I paid for lunch and set up autopay for my plan",
                sender = regularNumber,
                isContact = false,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PERSONAL)
    }
}
