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
import timber.log.Timber

/**
 * Round 62 — the category sheet's actions (Mark all as read, Delete all
 * messages, Auto-delete 24h). Extracted from [ConversationsViewModel]
 * so the ViewModel stays under Detekt's TooManyFunctions threshold:
 * the three methods are a cohesive unit over [repo] + [settings] +
 * the category id map, and baselining a new crossing to silence it is
 * not how this project treats Detekt. Callers reach the handler
 * through `ConversationsViewModel.categoryActions`; the methods keep
 * the exact behavior they had on the ViewModel (launched on [scope]).
 *
 * Round 72 — the ids resolve through a SUSPEND function at call time
 * ([categoryConversationIds]), not a pre-built map read: the
 * management screen's copy of that map was a `stateIn` flow nobody
 * ever collected, so it stayed empty forever and "Delete all
 * messages" silently no-op'd there (round 71 diagnosis). Resolving
 * at call time makes the handler independent of any UI collection.
 */
class CategoryActionsHandler(
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val categoryConversationIds: suspend (MessageCategory) -> List<Long>,
) {

    /**
     * Round 62 — the category sheet's "Mark all as read": every
     * conversation of the category goes through the SAME
     * [ConversationRepository.markRead] path as opening a thread —
     * so the linked-device badge clearing (round 62 item 2's
     * read/dismiss frame) fires for these messages too once it
     * lands, with no second, parallel badge path. The ids resolve
     * at call time (see the class note); an empty category is a
     * no-op.
     */
    fun markCategoryAsRead(category: MessageCategory) = scope.launch {
        val ids = categoryConversationIds(category)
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
     *
     * Round 72 — the empty-ids no-op and the deleted count are
     * both logged: the old path logged nothing, which is why the
     * management screen's silent no-op and a genuinely empty
     * category were indistinguishable in the field.
     */
    fun deleteAllMessagesInCategory(category: MessageCategory) = scope.launch {
        val ids = categoryConversationIds(category)
        if (ids.isEmpty()) {
            Timber.i("Category delete-all: no conversations in %s, nothing to delete", category)
            return@launch
        }
        runCatching { repo.deleteAllMessagesInConversations(ids) }
            .onSuccess { deleted ->
                Timber.i(
                    "Category delete-all: deleted %d messages from %d conversations in %s",
                    deleted,
                    ids.size,
                    category,
                )
            }
            .onFailure { Timber.w(it, "Category delete-all: failed for %s", category) }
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
