/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.repository.ConversationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Round 62 — the category sheet's actions (Mark all as read, Delete all
 * messages, Auto-delete 24h). Extracted from [ConversationsViewModel]
 * so the ViewModel stays under Detekt's TooManyFunctions threshold:
 * the three methods are a cohesive unit over [repo] + [settings] +
 * the category id map, and baselining a new crossing to silence it is
 * not how this project treats Detekt. Callers reach the handler
 * through `ConversationsViewModel.categoryActions`; the methods keep
 * the exact behavior they had on the ViewModel (launched on [scope]).
 */
class CategoryActionsHandler(
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val categoryConversationIds: () -> Map<MessageCategory, List<Long>>,
) {

    /**
     * Round 62 — the category sheet's "Mark all as read": every
     * conversation of the category goes through the SAME
     * [ConversationRepository.markRead] path as opening a thread —
     * so the linked-device badge clearing (round 62 item 2's
     * read/dismiss frame) fires for these messages too once it
     * lands, with no second, parallel badge path. The ids come
     * from the state's pre-filter map (every tab's ids, whatever
     * is selected); an empty category is a no-op.
     */
    fun markCategoryAsRead(category: MessageCategory) = scope.launch {
        val ids = categoryConversationIds()[category].orEmpty()
        for (id in ids) {
            runCatching { repo.markRead(id) }
        }
    }

    /**
     * Round 62 — the category sheet's "Delete all messages"
     * (after its confirmation popup): every message of every
     * conversation in the category is deleted through
     * [ConversationRepository.deleteAllMessagesInConversations].
     * The conversations themselves stay (empty threads) and the
     * category is NOT deleted — only emptied. A conversation
     * whose messages are gone reclassifies on its live rule
     * (latest message + sticky), so its tab may move or vanish
     * on the next emission; that is the existing classification,
     * not a deletion of the category.
     */
    fun deleteAllMessagesInCategory(category: MessageCategory) = scope.launch {
        val ids = categoryConversationIds()[category].orEmpty()
        if (ids.isEmpty()) return@launch
        runCatching { repo.deleteAllMessagesInConversations(ids) }
    }

    /**
     * Round 62 — the category sheet's "Auto delete messages after
     * 24 hours" toggle: flips the same-named
     * `conversations.autoDelete24hCategories` entry the worker's
     * 24-hour purge reads (`TelephonySyncWorker`). Same shape as
     * [ConversationsViewModel.toggleCategoryMute].
     */
    fun toggleCategoryAutoDelete24h(category: MessageCategory) = scope.launch {
        settings.update {
            val enabled = if (category in it.conversations.autoDelete24hCategories) {
                it.conversations.autoDelete24hCategories - category
            } else {
                it.conversations.autoDelete24hCategories + category
            }
            it.copy(
                conversations = it.conversations.copy(autoDelete24hCategories = enabled),
            )
        }
    }
}
