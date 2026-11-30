/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 item 18 — the reply quote names its ACTUAL sender
 * ([replyQuoteSenderLabel]), never the conversation name. The
 * old rule used the conversation's display name for every
 * incoming target, so in a group every quote was mislabelled
 * with the group name instead of the person who wrote it.
 */
class ReplyQuotePreviewTest {

    private companion object {
        const val YOU = "You"
        const val GROUP_NAME = "Family group"
        const val MARIE = "Marie"
        const val ADDRESS = "+33600000001"
        const val UNKNOWN_ADDRESS = "+33600000002"
    }

    private fun label(
        isOutgoing: Boolean,
        isGroup: Boolean = false,
        targetAddress: String = ADDRESS,
        memberNames: Map<String, String> = emptyMap(),
        conversationDisplayName: String? = null,
    ): String = replyQuoteSenderLabel(
        isOutgoing = isOutgoing,
        isGroup = isGroup,
        targetAddress = targetAddress,
        memberNames = memberNames,
        conversationDisplayName = conversationDisplayName,
        youLabel = YOU,
    )

    @Test
    fun `outgoing target is always You`() {
        assertThat(label(isOutgoing = true)).isEqualTo(YOU)
        assertThat(
            label(
                isOutgoing = true,
                isGroup = true,
                conversationDisplayName = GROUP_NAME,
            ),
        ).isEqualTo(YOU)
    }

    @Test
    fun `one-to-one incoming target is the conversation display name`() {
        assertThat(
            label(isOutgoing = false, conversationDisplayName = MARIE),
        ).isEqualTo(MARIE)
    }

    @Test
    fun `one-to-one incoming target without a display name falls back to the address`() {
        assertThat(label(isOutgoing = false)).isEqualTo(ADDRESS)
    }

    @Test
    fun `group incoming target is the per-sender member name, not the group name`() {
        assertThat(
            label(
                isOutgoing = false,
                isGroup = true,
                memberNames = mapOf(ADDRESS to MARIE),
                conversationDisplayName = GROUP_NAME,
            ),
        ).isEqualTo(MARIE)
    }

    @Test
    fun `group incoming target without a member name falls back to the address`() {
        assertThat(
            label(
                isOutgoing = false,
                isGroup = true,
                targetAddress = UNKNOWN_ADDRESS,
                memberNames = mapOf(ADDRESS to MARIE),
                conversationDisplayName = GROUP_NAME,
            ),
        ).isEqualTo(UNKNOWN_ADDRESS)
    }
}
