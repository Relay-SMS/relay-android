/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.flow.first

/**
 * Relay Pro — whether a filter rule decides this notification's
 * mute, mirroring the list's routing: a conversation assigned by
 * hand is never re-filed by a rule (null — the caller's existing
 * checks decide), otherwise the first enabled matching rule
 * files it, and the notification is muted exactly when the
 * rule's TARGET category is muted — routing into a muted
 * category silences, routing out of one rings, and the
 * classifier's own mute no longer applies either way.
 *
 * Keyword rules match the full incoming [body] here (the list
 * matches its preview). Fail open like the category mute around
 * it: any read failure answers null and the message notifies
 * under the existing rules — a missed notification is worse
 * than one extra ring.
 *
 * @return true = muted by the rule's target, false = filed by a
 * rule into an unmuted category (ring), null = no rule applies.
 */
internal suspend fun filterRuleMuteDecision(
    repo: CustomCategoryRepository?,
    conversationId: Long,
    senderAddress: String,
    senderName: String?,
    body: String?,
    classifierCategory: MessageCategory,
    mutedBuiltins: Set<MessageCategory>,
    mutedCustomIds: Set<Long>,
): Boolean? {
    // Without Pro the rules are disabled and decide nothing.
    if (!ProEntitlement.isPro) return null
    val store = repo ?: return null
    return runCatching {
        val rules = store.observeFilterRules().first()
        if (rules.none { it.enabled }) return@runCatching null
        val explicitCustom = store.observeCategoryIdsForConversation(conversationId)
            .first()
        val explicitBuiltin = store.observeBuiltinAssignmentsForConversation(conversationId)
            .first()
        if (explicitCustom.isNotEmpty() || explicitBuiltin.isNotEmpty()) {
            return@runCatching null
        }
        val knownCustomIds = store.observeAll().first().map { it.id }.toSet()
        val rule = CustomFilterRule.firstMatch(
            rules = rules,
            knownCustomIds = knownCustomIds,
            senderAddresses = listOf(senderAddress),
            senderName = senderName,
            latestBody = body,
            classifierCategory = classifierCategory,
        ) ?: return@runCatching null
        val builtin = rule.targetBuiltin
        val customId = rule.targetCustomId
        when {
            builtin != null -> builtin in mutedBuiltins
            customId != null -> customId in mutedCustomIds
            else -> null
        }
    }.getOrNull()
}
