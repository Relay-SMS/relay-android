/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.relay.sms.domain.categories.MessageCategory
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CategoryMuteGateTest {

    @Test
    fun `explicit muted Promotional silences a Personal follow-up`() {
        assertTrue(
            categoryMuteDecision(
                explicitBuiltins = setOf(MessageCategory.PROMOTIONAL),
                explicitCustoms = emptySet(),
                filterDecision = null,
                classified = MessageCategory.PERSONAL,
                mutedBuiltins = setOf(MessageCategory.PROMOTIONAL),
                mutedCustoms = emptySet(),
            ),
        )
    }

    @Test
    fun `explicit Personal only rings despite Promotional body`() {
        assertFalse(
            categoryMuteDecision(
                explicitBuiltins = setOf(MessageCategory.PERSONAL),
                explicitCustoms = emptySet(),
                filterDecision = null,
                classified = MessageCategory.PROMOTIONAL,
                mutedBuiltins = setOf(MessageCategory.PROMOTIONAL),
                mutedCustoms = emptySet(),
            ),
        )
    }

    @Test
    fun `explicit muted custom silences group reaction and MMS shapes`() {
        assertTrue(
            categoryMuteDecision(
                explicitBuiltins = emptySet(),
                explicitCustoms = setOf(7L),
                filterDecision = null,
                classified = MessageCategory.PERSONAL,
                mutedBuiltins = emptySet(),
                mutedCustoms = setOf(7L),
            ),
        )
    }

    @Test
    fun `filter target decides in both directions`() {
        assertTrue(
            categoryMuteDecision(
                explicitBuiltins = emptySet(),
                explicitCustoms = emptySet(),
                filterDecision = true,
                classified = MessageCategory.PERSONAL,
                mutedBuiltins = setOf(MessageCategory.PROMOTIONAL),
                mutedCustoms = emptySet(),
            ),
        )
        assertFalse(
            categoryMuteDecision(
                explicitBuiltins = emptySet(),
                explicitCustoms = emptySet(),
                filterDecision = false,
                classified = MessageCategory.PROMOTIONAL,
                mutedBuiltins = setOf(MessageCategory.PROMOTIONAL),
                mutedCustoms = emptySet(),
            ),
        )
    }

    @Test
    fun `classifier or sticky Promotional silences without assignment`() {
        assertTrue(
            categoryMuteDecision(
                explicitBuiltins = emptySet(),
                explicitCustoms = emptySet(),
                filterDecision = null,
                classified = MessageCategory.PROMOTIONAL,
                mutedBuiltins = setOf(MessageCategory.PROMOTIONAL),
                mutedCustoms = emptySet(),
            ),
        )
    }
}
