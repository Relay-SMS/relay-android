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
 * Home-warranty pitch (Kristin 2026-12-28) — the sample below filed
 * Personal: it has no cold-pitch offer marker, its introduction uses
 * "from" (not a business intro), and it has no "interested" closer.
 * The fix is a stranger-gated PAIR — an eligibility/coverage pitch
 * phrase together with a sales next step (best email / send a quote
 * or estimate) — and deliberately no bare "warranty", "coverage",
 * "approved", "email" or "quote" keywords: either half alone is
 * ordinary language, pinned by the guards below.
 */
class MessageClassifierHomeWarrantyTest {

    private val regularNumber = PhoneAddress.of("+15551234567")

    private val sampleBody = "Hi, it's Alex from American Home Warranty. " +
        "Your home is approved for coverage on A/C, heating, plumbing & " +
        "appliances. What's the best email to send your quote?"

    private fun stranger(body: String): MessageCategory = MessageClassifier.classify(
        body = body,
        sender = regularNumber,
        isContact = false,
        isGroup = false,
    )

    // ──────── The reported sample and a variant ────────

    @Test fun `home warranty sample from a stranger is promotional`() {
        assertThat(stranger(sampleBody)).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `eligible for coverage with send estimate variant is promotional`() {
        assertThat(
            stranger(
                "Good news, your home is eligible for coverage. " +
                    "Can I send you an estimate?",
            ),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    @Test fun `home warranty with send quote variant is promotional`() {
        assertThat(
            stranger("We offer home warranty plans. I can send you a quote today."),
        ).isEqualTo(MessageCategory.PROMOTIONAL)
    }

    // ──────── False-positive guards ────────

    @Test fun `home warranty sample from a contact is personal`() {
        assertThat(
            MessageClassifier.classify(
                body = sampleBody,
                sender = regularNumber,
                isContact = true,
                isGroup = false,
            ),
        ).isEqualTo(MessageCategory.PERSONAL)
    }

    @Test fun `home warranty sample in a group is personal`() {
        assertThat(
            MessageClassifier.classify(
                body = sampleBody,
                sender = null,
                isContact = false,
                isGroup = true,
            ),
        ).isEqualTo(MessageCategory.PERSONAL)
    }

    @Test fun `stranger warranty claim denial is personal`() {
        assertThat(
            stranger("My home warranty denied my plumbing claim yesterday, so annoying."),
        ).isEqualTo(MessageCategory.PERSONAL)
    }

    @Test fun `stranger best email quote ask without coverage pitch is personal`() {
        assertThat(
            stranger("What's the best email to send your quote for the photos?"),
        ).isEqualTo(MessageCategory.PERSONAL)
    }

    @Test fun `stranger home warranty mention without sales next step is personal`() {
        assertThat(
            stranger("I bought a home warranty last year and it covered the furnace."),
        ).isEqualTo(MessageCategory.PERSONAL)
    }

    @Test fun `stranger approved for coverage without sales next step is personal`() {
        assertThat(
            stranger("Your home is approved for coverage on plumbing and appliances."),
        ).isEqualTo(MessageCategory.PERSONAL)
    }
}
