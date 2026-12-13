/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.DeviceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Round 64 — the custom-category sheet's actions (Mark all as read,
 * Delete all messages, Auto-delete 24h). The twin of
 * [CategoryActionsHandler] for user-created categories, extracted from
 * [ConversationsViewModel] for the same reason: the ViewModel stays
 * under Detekt's TooManyFunctions threshold. The three methods are a
 * cohesive unit over [repo] + [settings] + the custom-category id
 * map, and keep the exact behaviour of their built-in twins (launched
 * on [scope]).
 *
 * Round 72 — the ids resolve through a SUSPEND function at call time
 * ([customCategoryConversationIds]), not a pre-built map read: the
 * management screen's copy of that map was a `stateIn` flow nobody
 * ever collected, so it stayed empty forever and "Delete all
 * messages" silently no-op'd there (round 71 diagnosis — the user
 * confirmed on device that the conversation kept its messages).
 * Resolving at call time makes the handler independent of any UI
 * collection.
 *
 * Item 8 — the pill path now resolves the same way (see
 * [resolveCustomCategoryConversationIds]): the list ViewModel's
 * `state` map is no longer read here at all. Every delete outcome
 * is also reported through [onDeleteAllOutcome] (see
 * [CategoryDeleteAllOutcome]).
 */
class CustomCategoryActionsHandler(
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val customCategoryConversationIds: suspend (Long) -> List<Long>,
    private val onDeleteAllOutcome: (CategoryDeleteAllOutcome) -> Unit = {},
) {

    /**
     * Round 64 — the custom-category sheet's "Mark all as read":
     * every conversation assigned to the category goes through the
     * SAME [ConversationRepository.markRead] path as opening a thread.
     * The ids resolve at call time (see the class note).
     */
    fun markCustomCategoryAsRead(categoryId: Long) = scope.launch {
        val ids = customCategoryConversationIds(categoryId)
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
     *
     * Round 72 — the empty-ids no-op and the deleted count are
     * both logged: the old path logged nothing, which is why the
     * management screen's silent no-op and a genuinely empty
     * category were indistinguishable in the field.
     *
     * Tablet (client mode) — gated OFF, like the built-in twin
     * ([CategoryActionsHandler.deleteAllMessagesInCategory]):
     * no delete frame to the hub exists, so this would erase
     * only the tablet's mirrored copies. The UI hides the row
     * in client mode; this guard is the backstop.
     */
    fun deleteAllMessagesInCustomCategory(categoryId: Long) = scope.launch {
        if (settings.hydratedOrNull()?.mode == DeviceMode.CLIENT) {
            Timber.i(
                "Category delete-all: gated off in client mode for custom category %d",
                categoryId,
            )
            return@launch
        }
        val ids = customCategoryConversationIds(categoryId)
        if (ids.isEmpty()) {
            Timber.i(
                "Category delete-all: no conversations in custom category %d, nothing to delete",
                categoryId,
            )
            onDeleteAllOutcome(CategoryDeleteAllOutcome.Empty)
            return@launch
        }
        runCatching { repo.deleteAllMessagesInConversations(ids) }
            .onSuccess { deleted ->
                Timber.i(
                    "Category delete-all: deleted %d messages from %d conversations " +
                        "in custom category %d",
                    deleted,
                    ids.size,
                    categoryId,
                )
                onDeleteAllOutcome(CategoryDeleteAllOutcome.Deleted(deleted))
            }
            .onFailure {
                Timber.w(it, "Category delete-all: failed for custom category %d", categoryId)
                onDeleteAllOutcome(CategoryDeleteAllOutcome.Failed)
            }
    }

    /**
     * Round 64 — the custom-category sheet's "Auto delete messages
     * after 24 hours" toggle: flips the same-named
     * `conversations.autoDelete24hCustomCategoryIds` entry the
     * worker's 24-hour purge reads
     * (`TelephonySyncWorker`). Same shape as
     * [CategoryActionsHandler.toggleCategoryAutoDelete24h]:
     * enabling is Relay Pro, already-enabled keeps running after
     * a lapse, turning off is always allowed.
     */
    fun toggleCustomCategoryAutoDelete24h(categoryId: Long) = scope.launch {
        val alreadyEnabled = settings.hydratedOrNull()?.conversations
            ?.autoDelete24hCustomCategoryIds?.contains(categoryId) == true
        if (!alreadyEnabled && !ProEntitlement.isPro) return@launch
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
