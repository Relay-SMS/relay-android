/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.categories.MessageClassifier
import com.relay.sms.domain.model.Conversation

/**
 * Relay Pro — custom filter rules applied to the conversation
 * list. The routing merges INTO the explicit-assignment maps the
 * list already computes with, so tabs, filtering, unread sums,
 * and category action targets all follow the rule with no second
 * computation to drift:
 *
 * - a conversation the user assigned by hand (any explicit row)
 *   is never re-filed by a rule;
 * - otherwise the first enabled matching rule (creation order)
 *   files it into its target instead of the classifier category;
 * - a rule targeting a deleted custom category is skipped.
 *
 * Without Pro the rules are kept but disabled: they file
 * nothing (Kristin 2026-12-13 — a downgrade stops custom
 * filtering; the rules can only be deleted until Pro returns).
 *
 * Keyword rules match the list preview (the latest message text
 * the row carries); the notification path matches the full
 * incoming body. Notes are not conversations and are never
 * routed. The merged maps are for display / actions only — the
 * assign sheet keeps reading the explicit maps, so saving from
 * the sheet pins a manual assignment rather than baking a rule
 * outcome in.
 */

/** The assignment maps with rule routing merged in. */
internal data class RuleRoutedAssignments(
    /** Conversation id -> effective built-ins (explicit + rule-routed). */
    val builtinAssignments: Map<Long, Set<MessageCategory>>,
    /** Custom category id -> conversation ids (explicit + rule-routed). */
    val customAssignments: Map<Long, List<Long>>,
    /** Conversation ids holding any custom row, explicit or rule-routed. */
    val explicitCustomIds: Set<Long>,
)

/**
 * Merges [rules] routing for [conversations] into the explicit
 * assignment maps. With no enabled rules the maps pass through
 * unchanged (the free / no-rules list is byte-identical).
 */
internal fun applyFilterRules(
    conversations: List<Conversation>,
    builtinAssignments: Map<Long, Set<MessageCategory>>,
    customAssignments: Map<Long, List<Long>>,
    rules: List<CustomFilterRule>,
    knownCustomIds: Set<Long>,
    isPro: Boolean,
): RuleRoutedAssignments {
    val explicitCustomIds = customAssignments.values.flatten().toSet()
    if (!isPro || rules.none { it.enabled }) {
        return RuleRoutedAssignments(builtinAssignments, customAssignments, explicitCustomIds)
    }
    val mergedBuiltins = HashMap(builtinAssignments)
    val mergedCustoms = customAssignments.mapValues { it.value.toMutableList() }
        .toMutableMap()
    val mergedCustomIds = explicitCustomIds.toMutableSet()
    for (conversation in conversations) {
        val rule = ruleFor(
            conversation,
            builtinAssignments,
            explicitCustomIds,
            rules,
            knownCustomIds,
        )
        val builtin = rule?.targetBuiltin
        val customId = rule?.targetCustomId
        when {
            builtin != null -> mergedBuiltins[conversation.id] = setOf(builtin)
            customId != null -> {
                mergedCustoms.getOrPut(customId) { ArrayList() } += conversation.id
                mergedCustomIds += conversation.id
            }
        }
    }
    return RuleRoutedAssignments(mergedBuiltins, mergedCustoms, mergedCustomIds)
}

/** The first rule filing [conversation], or null (manual assignment wins). */
private fun ruleFor(
    conversation: Conversation,
    builtinAssignments: Map<Long, Set<MessageCategory>>,
    explicitCustomIds: Set<Long>,
    rules: List<CustomFilterRule>,
    knownCustomIds: Set<Long>,
): CustomFilterRule? {
    val hasExplicit = builtinAssignments[conversation.id].orEmpty().isNotEmpty() ||
        conversation.id in explicitCustomIds
    return if (hasExplicit) {
        null
    } else {
        CustomFilterRule.firstMatch(
            rules = rules,
            knownCustomIds = knownCustomIds,
            senderAddresses = conversation.addresses.map { it.raw },
            senderName = conversation.displayName,
            latestBody = conversation.lastMessagePreview,
            classifierCategory = MessageClassifier.classifyConversation(conversation),
        )
    }
}
