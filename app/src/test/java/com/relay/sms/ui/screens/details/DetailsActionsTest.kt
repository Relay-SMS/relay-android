/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.google.common.truth.Truth.assertThat
import com.relay.sms.ui.screens.compose.ComposeViewModel
import org.junit.jupiter.api.Test

/** Details action row — states, shared vCard, group preselection. */
class DetailsActionsTest {

    @Test fun `known contact with email shows Call Email Share Add`() {
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 1,
                hasEmail = true,
            ),
        ).containsExactly(
            DetailsContactAction.Call,
            DetailsContactAction.Email,
            DetailsContactAction.Share,
            DetailsContactAction.Add,
        ).inOrder()
    }

    @Test fun `no email and unknown never show Email`() {
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 1,
                hasEmail = false,
            ),
        ).containsExactly(
            DetailsContactAction.Call,
            DetailsContactAction.Share,
            DetailsContactAction.Add,
        ).inOrder()
    }

    @Test fun `group shows Add alone, note and empty show none`() {
        assertThat(
            detailsContactActions(
                isGroup = true,
                isNote = false,
                addressCount = 3,
                hasEmail = true,
            ),
        ).containsExactly(DetailsContactAction.Add)
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = true,
                addressCount = 1,
                hasEmail = true,
            ),
        ).isEmpty()
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 0,
                hasEmail = false,
            ),
        ).isEmpty()
    }

    @Test fun `vCard escapes values and carries number and emails`() {
        assertThat(
            buildContactVCard(
                displayName = "Marie; Curie, Dr.",
                number = "+15551234567",
                emails = listOf("marie@example.com", "marie@example.com"),
            ),
        ).isEqualTo(
            "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Marie\\; Curie\\, Dr.\r\n" +
                "TEL;TYPE=CELL:+15551234567\r\nEMAIL:marie@example.com\r\n" +
                "END:VCARD\r\n",
        )
        assertThat(contactShareFileName("Marie/Curie", "+15551234567"))
            .isEqualTo("MarieCurie.vcf")
    }

    @Test fun `group preselection dedupes and needs two members`() {
        assertThat(
            ComposeViewModel.initialRecipients(
                initialAddress = null,
                initialAddresses = "+15551234567\n+15551234567\n5557654321",
            ).map { it.raw },
        ).containsExactly("+15551234567", "5557654321").inOrder()
        assertThat(ComposeViewModel.canCreateGroup(1)).isFalse()
        assertThat(ComposeViewModel.canCreateGroup(2)).isTrue()
    }
}
