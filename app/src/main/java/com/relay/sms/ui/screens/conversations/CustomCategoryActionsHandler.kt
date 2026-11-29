/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.repository.ConversationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Round 64 — the custom-category sheet's actions (Mark all as read,
 * Delete all messages, Auto-delete 24h). The twin of
 * [CategoryActionsHandler] for user-created categories, extracted from
 * [ConversationsViewModel] for the same reason: the ViewModel stays
 * under Detekt's TooManyFunctions threshold. The three methods are a
 * cohesive unit over [repo] + [settings] + the custom-category id
 * map, and keep the exact behaviour of their built-in twins (launched
 * on [scope]). The ids come from the state's pre-filter map (every
 * tab's ids, whatever is selected); an empty category is a no-op.
 */
class CustomCategoryActionsHandler(
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val customCategoryConversationIds: () -> Map<Long, List<Long>>,
) {

    /**
     * Round 64 — the custom-category sheet's "Mark all as read":
     * every conversation assigned to the category goes through the
     * SAME [ConversationRepository.markRead] path as opening a thread.
     */
    fun markCustomCategoryAsRead(categoryId: Long) = scope.launch {
        val ids = customCategoryConversationIds()[categoryId].orEmpty()
        for (id in ids) {
            runCatching { repo.markRead(id) }
        }
    }

    /**
     * Round 64 — the custom-category sheet's "Delete all messages"
     * (after its confirmation popup): every message of every
     * conversation assigned to the category is deleted through
     * [ConversationRepository.deleteAllMessagesInConversations]. The
     * conversations themselves stay (empty threads) and the category
     * is NOT deleted — only emptied.
     */
    fun deleteAllMessagesInCustomCategory(categoryId: Long) = scope.launch {
        val ids = customCategoryConversationIds()[categoryId].orEmpty()
        if (ids.isEmpty()) return@launch
        runCatching { repo.deleteAllMessagesInConversations(ids) }
    }

    /**
     * Round 64 — the custom-category sheet's "Auto delete messages
     * after 24 hours" toggle: flips the same-named
     * `conversations.autoDelete24hCustomCategoryIds` entry the
     * worker's 24-hour purge reads
     * (`TelephonySyncWorker`). Same shape as
     * [CategoryActionsHandler.toggleCategoryAutoDelete24h].
     */
    fun toggleCustomCategoryAutoDelete24h(categoryId: Long) = scope.launch {
        settings.update {
            val enabled = if (categoryId in it.conversations.autoDelete24hCustomCategoryIds) {
                it.conversations.autoDelete24hCustomCategoryIds - categoryId
            } else {
                it.conversations.autoDelete24hCustomCategoryIds + categoryId
            }
            it.copy(
                conversations = it.conversations.copy(
                    autoDelete24hCustomCategoryIds = enabled,
                ),
            )
        }
    }
}
