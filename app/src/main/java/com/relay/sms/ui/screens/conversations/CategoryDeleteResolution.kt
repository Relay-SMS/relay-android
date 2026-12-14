/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.flow.first

/**
 * Item 8 — the category pill's "Delete all messages" (and "Mark all
 * as read") resolve their conversation ids AUTHORITATIVELY at call
 * time, from fresh first emissions of the conversations and both
 * assignment flows — never from the list ViewModel's `state` map.
 *
 * The pill path read `state.value.categoryConversationIds`, a
 * `stateIn(WhileSubscribed(5_000))` map: when that map was empty at
 * the tap (its combine had not emitted, or its subscription had
 * lapsed), the delete ran with an empty id list and silently no-op'd
 * — and the handler only logged, so "nothing happens" was all the
 * user ever saw. The management screen was fixed the same way in
 * round 72 ([CustomCategoriesViewModel.builtinConversationIdsFor]);
 * this is the pill path's twin, kept as top-level functions (not
 * ViewModel methods) so [ConversationsViewModel] stays under
 * Detekt's TooManyFunctions threshold, and so the resolution is
 * unit-testable without a ViewModel harness.
 *
 * Both resolvers deliberately ignore the search query: the sheet's
 * delete-all empties the WHOLE category, not just the rows matching
 * a search that is not even visible while the tabs show.
 */
internal suspend fun resolveBuiltinCategoryConversationIds(
    repo: ConversationRepository,
    customCategoryRepo: CustomCategoryRepository?,
    archived: Boolean,
    category: MessageCategory,
): List<Long> {
    val conversations = repo.observeAll(includeArchived = archived).first()
    val builtinAssigns = customCategoryRepo?.observeAllBuiltinAssignments()?.first()
        ?: emptyMap()
    val customAssigns = customCategoryRepo?.observeAllAssignments()?.first()
        ?: emptyMap()
    // Relay Pro — rule-routed conversations are in the tab, so
    // they are in its action set too (same merge as the list).
    // A failed rule read falls back to the explicit maps: the
    // action set must never break because rules could not load.
    val rules = runCatching {
        customCategoryRepo?.observeFilterRules()?.first().orEmpty()
    }.getOrDefault(emptyList())
    val knownCustomIds = runCatching {
        customCategoryRepo?.observeAll()?.first()?.map { it.id }?.toSet().orEmpty()
    }.getOrDefault(emptySet())
    val routed = applyFilterRules(
        conversations = conversations,
        builtinAssignments = builtinAssigns,
        customAssignments = customAssigns,
        rules = rules,
        knownCustomIds = knownCustomIds,
        isPro = ProEntitlement.isPro,
    )
    return categoryConversationIds(
        conversations,
        routed.builtinAssignments,
        routed.explicitCustomIds,
    )[category].orEmpty()
}

/**
 * Item 8 — the custom-category twin of
 * [resolveBuiltinCategoryConversationIds]: the DAO cross-ref query
 * is the authoritative source (same call the management screen
 * uses), so no computation is needed. A null repo (tests) means no
 * custom categories exist at all, so the answer is empty — there
 * are no assignments to compute from either.
 */
internal suspend fun resolveCustomCategoryConversationIds(
    customCategoryRepo: CustomCategoryRepository?,
    categoryId: Long,
    repo: ConversationRepository? = null,
    archived: Boolean = false,
): List<Long> {
    val customRepo = customCategoryRepo ?: return emptyList()
    val explicit = customRepo.conversationIdsForCategory(categoryId)
    // Relay Pro — plus the conversations a filter rule files
    // here (they show in the tab, so its actions cover them).
    // Without the conversation repo (older callers / tests) the
    // explicit set is the whole answer, as before.
    val rules = runCatching { customRepo.observeFilterRules().first() }
        .getOrDefault(emptyList())
    val conversations = if (!ProEntitlement.isPro || rules.none { it.enabled }) {
        null
    } else {
        runCatching { repo?.observeAll(includeArchived = archived)?.first() }.getOrNull()
    }
    val routed = conversations?.let { rows ->
        runCatching {
            applyFilterRules(
                conversations = rows,
                builtinAssignments = customRepo.observeAllBuiltinAssignments().first(),
                customAssignments = customRepo.observeAllAssignments().first(),
                rules = rules,
                knownCustomIds = customRepo.observeAll().first().map { it.id }.toSet(),
                isPro = ProEntitlement.isPro,
            )
        }.getOrNull()
    }
    // Explicit ids always count (the DAO query is authoritative
    // for them); rule-routed ids join from the conversations in
    // this view.
    val present = conversations.orEmpty().mapTo(HashSet()) { it.id }
    val ruleRouted = routed?.customAssignments?.get(categoryId).orEmpty()
        .filter { it in present }
    return (explicit + ruleRouted).distinct()
}
