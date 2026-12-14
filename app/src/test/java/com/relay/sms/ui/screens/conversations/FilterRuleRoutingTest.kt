/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Relay Pro — filter-rule routing merged into the list's
 * assignment maps: a rule files a conversation instead of the
 * classifier, a manual assignment always wins, a deleted custom
 * target is skipped, and no rules means the maps pass through
 * unchanged (the free list is identical).
 */
class FilterRuleRoutingTest {

    private fun conversation(
        id: Long,
        address: String = "+15550134",
        name: String? = null,
        preview: String? = "hello",
    ) = Conversation(
        id = id,
        threadId = null,
        addresses = listOf(PhoneAddress.of(address)),
        displayName = name,
        lastMessageAt = 0L,
        lastMessagePreview = preview,
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
    )

    private fun keywordRule(
        targetBuiltin: MessageCategory? = MessageCategory.PROMOTIONAL,
        targetCustomId: Long? = null,
    ) = CustomFilterRule(
        id = 1,
        matchType = CustomFilterRule.MatchType.KEYWORD,
        matchValue = "invoice",
        targetBuiltin = targetBuiltin,
        targetCustomId = targetCustomId,
    )

    @Test
    fun `a keyword rule routes to a built-in instead of the classifier`() {
        val conv = conversation(1, preview = "Your invoice is ready")
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = emptyMap(),
            customAssignments = emptyMap(),
            rules = listOf(keywordRule()),
            knownCustomIds = emptySet(),
            isPro = true,
        )
        assertThat(routed.builtinAssignments[1])
            .containsExactly(MessageCategory.PROMOTIONAL)
        assertThat(
            effectiveBuiltinCategories(conv, routed.builtinAssignments, routed.explicitCustomIds),
        ).containsExactly(MessageCategory.PROMOTIONAL)
    }

    @Test
    fun `a rule routes to a custom category and out of the built-in tabs`() {
        val conv = conversation(1, preview = "Your invoice is ready")
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = emptyMap(),
            customAssignments = emptyMap(),
            rules = listOf(keywordRule(targetBuiltin = null, targetCustomId = 7)),
            knownCustomIds = setOf(7),
            isPro = true,
        )
        assertThat(routed.customAssignments[7]).containsExactly(1L)
        assertThat(routed.explicitCustomIds).contains(1L)
        assertThat(
            effectiveBuiltinCategories(conv, routed.builtinAssignments, routed.explicitCustomIds),
        ).isEmpty()
    }

    @Test
    fun `a manual assignment beats a rule`() {
        val conv = conversation(1, preview = "Your invoice is ready")
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = mapOf(1L to setOf(MessageCategory.PERSONAL)),
            customAssignments = emptyMap(),
            rules = listOf(keywordRule()),
            knownCustomIds = emptySet(),
            isPro = true,
        )
        assertThat(routed.builtinAssignments[1])
            .containsExactly(MessageCategory.PERSONAL)
    }

    @Test
    fun `a rule targeting a deleted custom category does not route`() {
        val conv = conversation(1, preview = "Your invoice is ready")
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = emptyMap(),
            customAssignments = emptyMap(),
            rules = listOf(keywordRule(targetBuiltin = null, targetCustomId = 99)),
            knownCustomIds = setOf(7),
            isPro = true,
        )
        assertThat(routed.builtinAssignments).isEmpty()
        assertThat(routed.customAssignments).isEmpty()
    }

    @Test
    fun `without Pro rules are kept but file nothing`() {
        val conv = conversation(1, preview = "Your invoice is ready")
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = emptyMap(),
            customAssignments = emptyMap(),
            rules = listOf(keywordRule()),
            knownCustomIds = emptySet(),
            isPro = false,
        )
        assertThat(routed.builtinAssignments).isEmpty()
        assertThat(routed.customAssignments).isEmpty()
        assertThat(routed.explicitCustomIds).isEmpty()
    }

    @Test
    fun `no rules leaves the maps unchanged`() {
        val conv = conversation(1)
        val builtins = mapOf(1L to setOf(MessageCategory.OTP))
        val customs = mapOf(7L to listOf(2L))
        val routed = applyFilterRules(
            conversations = listOf(conv),
            builtinAssignments = builtins,
            customAssignments = customs,
            rules = emptyList(),
            knownCustomIds = setOf(7),
            isPro = true,
        )
        assertThat(routed.builtinAssignments).isEqualTo(builtins)
        assertThat(routed.customAssignments).isEqualTo(customs)
        assertThat(routed.explicitCustomIds).containsExactly(2L)
    }
}
