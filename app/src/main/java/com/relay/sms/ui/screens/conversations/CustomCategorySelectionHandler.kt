/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Round 64 — the custom-category selection + assignment actions,
 * extracted from [ConversationsViewModel] (Detekt TooManyFunctions:
 * the ViewModel sits at the threshold, and these five methods live
 * here instead). The twin of [CustomCategoryActionsHandler] for the
 * selection side: picking a tab, muting a category, assigning a
 * conversation, creating-and-assigning, and the paid-gate predicate.
 *
 * The two selection flows live in the ViewModel (the state combine
 * reads them); this handler only mutates them. A null repo (tests)
 * reads as allowed and no-ops the writes, like the rest of the
 * custom-category behaviour.
 */
class CustomCategorySelectionHandler(
    private val repo: CustomCategoryRepository?,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope,
    private val selectedCategoryFlow: MutableStateFlow<MessageCategory?>,
    private val selectedCustomCategoryFlow: MutableStateFlow<Long?>,
) {
    /**
     * Picks a custom category tab. Tapping the selected pill again,
     * or All (`null`), clears the filter back to the full list. The
     * built-in selection is cleared alongside (mutually exclusive),
     * and the choice is persisted by category id on the application
     * scope, like [ConversationsViewModel.selectCategory].
     */
    fun selectCustomCategory(categoryId: Long?) {
        selectedCustomCategoryFlow.update { current ->
            if (current == categoryId || categoryId == null) null else categoryId
        }
        selectedCategoryFlow.value = null
        val next = selectedCustomCategoryFlow.value
        appScope.launch {
            runCatching {
                settings.update {
                    it.copy(
                        conversations = it.conversations.copy(
                            selectedCategory = null,
                            selectedCustomCategoryId = next,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Mutes / unmutes a custom category's notifications, from the
     * custom tab's long-press or the matching Settings toggle: both
     * flip the same `conversations.mutedCustomCategoryIds` entry.
     * The twin of [ConversationsViewModel.toggleCategoryMute] for
     * user-created categories.
     */
    fun toggleCustomCategoryMute(categoryId: Long) = scope.launch {
        settings.update {
            val muted = if (categoryId in it.conversations.mutedCustomCategoryIds) {
                it.conversations.mutedCustomCategoryIds - categoryId
            } else {
                it.conversations.mutedCustomCategoryIds + categoryId
            }
            it.copy(conversations = it.conversations.copy(mutedCustomCategoryIds = muted))
        }
    }

    /**
     * Assigns / unassigns one conversation to / from one custom
     * category, from the long-press assign sheet. Paid-gate hook
     * point 2: the check is the single
     * [CustomCategoryRepository.isCustomCategoriesAllowed] predicate
     * — open (allowed) until the paid tier ships.
     */
    fun setCustomCategoryAssignment(conversationId: Long, categoryId: Long, assign: Boolean) {
        scope.launch {
            val repo = repo ?: return@launch
            if (!repo.isCustomCategoriesAllowed()) return@launch
            if (assign) {
                repo.assign(conversationId, categoryId)
            } else {
                repo.unassign(conversationId, categoryId)
            }
        }
    }

    /**
     * Creates a custom category AND assigns the given conversation to
     * it in one step, for the assign sheet's "New category" row.
     * Paid-gate hook point 1: the check is the single
     * [CustomCategoryRepository.isCustomCategoriesAllowed] predicate
     * — open (allowed) until the paid tier ships.
     */
    fun createCustomCategoryAndAssign(conversationId: Long, name: String, colorArgb: Int?) {
        scope.launch {
            val repo = repo ?: return@launch
            if (!repo.isCustomCategoriesAllowed()) return@launch
            val id = repo.create(name, colorArgb)
            repo.assign(conversationId, id)
        }
    }

    /**
     * The paid gate's predicate, for the management-screen entry
     * points (hook point 3): a null repo (tests) reads as allowed,
     * like the rest of the custom-category behaviour.
     */
    fun isCustomCategoriesAllowed(): Boolean =
        repo?.isCustomCategoriesAllowed() ?: true
}
