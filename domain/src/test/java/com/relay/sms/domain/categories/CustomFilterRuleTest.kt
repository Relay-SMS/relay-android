/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.categories

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Relay Pro — filter-rule matching: sender (name, raw address,
 * digit fragment), keyword (case-insensitive, latest body),
 * category (the classifier's wire key), first enabled rule wins,
 * disabled rules skip, and a rule targeting a deleted custom
 * category never swallows a conversation.
 */
class CustomFilterRuleTest {

    private fun rule(
        id: Long = 1,
        type: CustomFilterRule.MatchType,
        value: String,
        targetBuiltin: MessageCategory? = MessageCategory.PROMOTIONAL,
        targetCustomId: Long? = null,
        enabled: Boolean = true,
    ) = CustomFilterRule(id, type, value, targetBuiltin, targetCustomId, enabled)

    @Test
    fun `sender matches name and address, case-insensitively`() {
        val byName = rule(type = CustomFilterRule.MatchType.SENDER, value = "deals")
        assertThat(
            byName.matches(listOf("+15550134"), "Mega Deals", "hi", MessageCategory.PERSONAL),
        ).isTrue()
        val byAddress = rule(type = CustomFilterRule.MatchType.SENDER, value = "555")
        assertThat(
            byAddress.matches(listOf("+1 (555) 013-4"), null, "hi", MessageCategory.PERSONAL),
        ).isTrue()
        assertThat(
            byName.matches(listOf("+33612345678"), "Marie", "hi", MessageCategory.PERSONAL),
        ).isFalse()
    }

    @Test
    fun `sender digit fragment matches through formatting`() {
        val fragment = rule(type = CustomFilterRule.MatchType.SENDER, value = "555 0134")
        assertThat(
            fragment.matches(listOf("+1 (555) 013-4999"), null, null, MessageCategory.OTHER),
        ).isTrue()
        // A two-digit fragment is too broad to match on digits.
        val short = rule(type = CustomFilterRule.MatchType.SENDER, value = "5 5")
        assertThat(
            short.matches(listOf("+33655123456"), null, null, MessageCategory.OTHER),
        ).isFalse()
    }

    @Test
    fun `keyword is word-boundary and accent-folded, like the desktop`() {
        val cat = rule(type = CustomFilterRule.MatchType.KEYWORD, value = "cat")
        assertThat(
            cat.matches(listOf("+1555"), null, "concatenate the files", MessageCategory.OTHER),
        ).isFalse()
        assertThat(
            cat.matches(listOf("+1555"), null, "the cat, asleep", MessageCategory.OTHER),
        ).isTrue()
        val facture = rule(type = CustomFilterRule.MatchType.KEYWORD, value = "facture")
        assertThat(
            facture.matches(listOf("+1555"), null, "Votre Facturé est prête", MessageCategory.OTHER),
        ).isTrue()
        val factureAccent = rule(type = CustomFilterRule.MatchType.KEYWORD, value = "facturé")
        assertThat(
            factureAccent.matches(listOf("+1555"), null, "Votre facture est prête", MessageCategory.OTHER),
        ).isTrue()
    }

    @Test
    fun `keyword matches the latest body, case-insensitively`() {
        val keyword = rule(type = CustomFilterRule.MatchType.KEYWORD, value = "invoice")
        assertThat(
            keyword.matches(listOf("+1555"), null, "Your INVOICE is ready", MessageCategory.OTHER),
        ).isTrue()
        assertThat(
            keyword.matches(listOf("+1555"), null, "see you at 9", MessageCategory.OTHER),
        ).isFalse()
        assertThat(
            keyword.matches(listOf("+1555"), null, null, MessageCategory.OTHER),
        ).isFalse()
    }

    @Test
    fun `category matches the classifier category wire key`() {
        val category = rule(
            type = CustomFilterRule.MatchType.CATEGORY,
            value = "promotional",
            targetBuiltin = null,
            targetCustomId = 7,
        )
        assertThat(
            category.matches(listOf("+1555"), null, "sale", MessageCategory.PROMOTIONAL),
        ).isTrue()
        assertThat(
            category.matches(listOf("+1555"), null, "sale", MessageCategory.PERSONAL),
        ).isFalse()
    }

    @Test
    fun `first enabled rule wins and disabled rules skip`() {
        val disabled = rule(
            id = 1,
            type = CustomFilterRule.MatchType.KEYWORD,
            value = "sale",
            targetBuiltin = MessageCategory.OTP,
            enabled = false,
        )
        val first = rule(
            id = 2,
            type = CustomFilterRule.MatchType.KEYWORD,
            value = "sale",
            targetBuiltin = MessageCategory.PROMOTIONAL,
        )
        val second = rule(
            id = 3,
            type = CustomFilterRule.MatchType.KEYWORD,
            value = "sale",
            targetBuiltin = MessageCategory.OTHER,
        )
        val match = CustomFilterRule.firstMatch(
            rules = listOf(disabled, first, second),
            knownCustomIds = emptySet(),
            senderAddresses = listOf("+1555"),
            senderName = null,
            latestBody = "big sale",
            classifierCategory = MessageCategory.PERSONAL,
        )
        assertThat(match?.id).isEqualTo(2)
    }

    @Test
    fun `a rule targeting a deleted custom category is skipped`() {
        val dangling = rule(
            id = 1,
            type = CustomFilterRule.MatchType.KEYWORD,
            value = "sale",
            targetBuiltin = null,
            targetCustomId = 99,
        )
        val fallback = rule(
            id = 2,
            type = CustomFilterRule.MatchType.KEYWORD,
            value = "sale",
            targetBuiltin = MessageCategory.OTHER,
        )
        val match = CustomFilterRule.firstMatch(
            rules = listOf(dangling, fallback),
            knownCustomIds = setOf(7),
            senderAddresses = listOf("+1555"),
            senderName = null,
            latestBody = "big sale",
            classifierCategory = MessageCategory.PERSONAL,
        )
        assertThat(match?.id).isEqualTo(2)
    }
}
