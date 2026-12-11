/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Round 71 — the members line under a named group's title
 * ([namedGroupMembersLine]): the same joined names/numbers the
 * header shows when the group has no name, and `null` everywhere
 * the header must not show the line.
 */
class GroupHeaderMembersTest {

    private fun conversation(
        customName: String?,
        displayName: String?,
        addresses: List<String>,
    ): Conversation = Conversation(
        id = 1L,
        threadId = null,
        addresses = addresses.map { PhoneAddress.of(it) },
        displayName = displayName,
        lastMessageAt = 0L,
        lastMessagePreview = null,
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
        customName = customName,
    )

    @Test fun `named group shows its display name`() {
        val line = namedGroupMembersLine(
            conversation(
                customName = "Family",
                displayName = "Mark, Michelle",
                addresses = listOf("+15551234567", "+33612345678"),
            ),
        )
        assertThat(line).isEqualTo("Mark, Michelle")
    }

    @Test fun `named group formats number parts of the display name`() {
        val line = namedGroupMembersLine(
            conversation(
                customName = "Family",
                displayName = "Mark, +15551234567",
                addresses = listOf("+15551234567", "+33612345678"),
            ),
        )
        assertThat(line).isEqualTo("Mark, +1 (555) 123-4567")
    }

    @Test fun `named group without a display name falls back to numbers`() {
        val line = namedGroupMembersLine(
            conversation(
                customName = "Family",
                displayName = null,
                addresses = listOf("+15551234567", "+33612345678"),
            ),
        )
        assertThat(line).isEqualTo("+1 (555) 123-4567, +33612345678")
    }

    @Test fun `unnamed group returns null`() {
        assertThat(
            namedGroupMembersLine(
                conversation(
                    customName = null,
                    displayName = "Mark, Michelle",
                    addresses = listOf("+15551234567", "+33612345678"),
                ),
            ),
        ).isNull()
    }

    @Test fun `blank custom name returns null`() {
        assertThat(
            namedGroupMembersLine(
                conversation(
                    customName = "   ",
                    displayName = "Mark, Michelle",
                    addresses = listOf("+15551234567", "+33612345678"),
                ),
            ),
        ).isNull()
    }

    @Test fun `one-to-one with a custom name returns null`() {
        assertThat(
            namedGroupMembersLine(
                conversation(
                    customName = "Family",
                    displayName = "Michelle",
                    addresses = listOf("+15551234567"),
                ),
            ),
        ).isNull()
    }

    @Test fun `recomposed title wins over the stored display name`() {
        // Address-book photos off: the members line shows the
        // Relay name, not the stored contact-joined name.
        val line = namedGroupMembersLine(
            conversation(
                customName = "Family",
                displayName = "Robert, Michelle",
                addresses = listOf("+15551234567", "+33612345678"),
            ),
            recomposedTitle = "Bob, Michelle",
        )
        assertThat(line).isEqualTo("Bob, Michelle")
    }

    @Test fun `null conversation returns null`() {
        assertThat(namedGroupMembersLine(null)).isNull()
    }
}
