/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.domain.categories.MessageCategory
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
    return categoryConversationIds(
        conversations,
        builtinAssigns,
        customAssigns.values.flatten().toSet(),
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
): List<Long> {
    val customRepo = customCategoryRepo ?: return emptyList()
    return customRepo.conversationIdsForCategory(categoryId)
}
