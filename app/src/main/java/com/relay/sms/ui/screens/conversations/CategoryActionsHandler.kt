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
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.DeviceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Item 8 — the outcome of a category "Delete all messages", for
 * user-visible feedback: the old path only logged, so an empty-ids
 * silent no-op and a genuine success looked identical to the user
 * ("nothing happens"). The handler reports every outcome through
 * [onDeleteAllOutcome]; the list ViewModel turns it into a snackbar
 * event, the management screen keeps the log-only behaviour (its
 * constructor leaves the callback at its no-op default).
 */
sealed interface CategoryDeleteAllOutcome {
    /** The category held no conversations: nothing to delete. */
    data object Empty : CategoryDeleteAllOutcome

    /** [count] messages were erased. */
    data class Deleted(val count: Int) : CategoryDeleteAllOutcome

    /** The delete threw: nothing is known to be deleted. */
    data object Failed : CategoryDeleteAllOutcome
}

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
 *
 * Item 8 — the pill path now resolves the same way (see
 * [resolveBuiltinCategoryConversationIds]): the list ViewModel's
 * `state` map is no longer read here at all.
 */
class CategoryActionsHandler(
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val categoryConversationIds: suspend (MessageCategory) -> List<Long>,
    private val onDeleteAllOutcome: (CategoryDeleteAllOutcome) -> Unit = {},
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
     *
     * Tablet (client mode) — gated OFF: there is no delete frame
     * to the hub (single-conversation delete is gated the same
     * way), so this would erase only the tablet's mirrored
     * copies and the next sync would bring them back. The UI
     * hides the row in client mode; this guard is the backstop
     * for a mode switch racing an open sheet. No outcome is
     * reported — the row was never offered.
     */
    fun deleteAllMessagesInCategory(category: MessageCategory) = scope.launch {
        if (settings.hydratedOrNull()?.mode == DeviceMode.CLIENT) {
            Timber.i("Category delete-all: gated off in client mode for %s", category)
            return@launch
        }
        val ids = categoryConversationIds(category)
        if (ids.isEmpty()) {
            Timber.i("Category delete-all: no conversations in %s, nothing to delete", category)
            onDeleteAllOutcome(CategoryDeleteAllOutcome.Empty)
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
                onDeleteAllOutcome(CategoryDeleteAllOutcome.Deleted(deleted))
            }
            .onFailure {
                Timber.w(it, "Category delete-all: failed for %s", category)
                onDeleteAllOutcome(CategoryDeleteAllOutcome.Failed)
            }
    }

    /**
     * Round 62 — the category sheet's "Auto delete messages after
     * 24 hours" toggle: flips the same-named
     * `conversations.autoDelete24hCategories` entry the worker's
     * 24-hour purge reads (`TelephonySyncWorker`). Same shape as
     * [ConversationsViewModel.toggleCategoryMute]. Enabling is
     * Relay Pro (Kristin 2026-12-13); an already-enabled category
     * keeps purging after a lapse and can always be turned off.
     */
    fun toggleCategoryAutoDelete24h(category: MessageCategory) = scope.launch {
        val alreadyEnabled = settings.hydratedOrNull()?.conversations
            ?.autoDelete24hCategories?.contains(category) == true
        if (!alreadyEnabled && !ProEntitlement.isPro) return@launch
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
