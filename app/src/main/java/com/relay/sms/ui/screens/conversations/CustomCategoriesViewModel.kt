/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.ManagedCategorySync
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.clientmode.ClientSendGateway
import com.relay.sms.domain.clientmode.NoOpClientSendGateway
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.VerificationCodeRetention
import com.relay.sms.system.scheduler.VerificationCodePurgeWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Round 64 — the categories management screen's ViewModel: the
 * categories in the user's order, plus create / rename / move /
 * delete. Free users open the screen to look around (Kristin
 * 2026-12-13); organizing ANY category — built-in or custom —
 * is Pro (Kristin 2026-12-14), and the paid gate is checked on
 * every create / rename / save / reorder / delete here as well
 * as in the UI, so no path organizes one for free. Mute, mark
 * all read, delete all messages and the OTP retention stay Free
 * (see [com.relay.sms.domain.licensing.CategoryOrganizationPolicy]).
 *
 * Round 67 — the screen lists the built-in filter categories too,
 * in ONE order with the customs (see [mergeCategoryOrder]), and
 * every box carries its own options: mute / unmute, mark all as
 * read, delete all messages, delete after 24h — except OTP, whose
 * box carries the verification-code retention instead of the
 * delete-after-24h option. The mute / mark / delete / auto-delete
 * actions reuse the list's handlers ([CategoryActionsHandler] for
 * built-ins, [CustomCategoryActionsHandler] for customs), so the
 * behaviour is exactly the tab long-press sheet's.
 *
 * Round 72 — the handlers resolve their conversation ids
 * AUTHORITATIVELY at call time (a DAO query for customs, a fresh
 * first-emission computation for built-ins), NOT from a `stateIn`
 * map: the old private maps were never collected by any UI, so
 * their combine never ran, they stayed `emptyMap()` forever, and
 * "Delete all messages" (and "Mark all as read") silently no-op'd
 * on this screen — the user confirmed the messages stayed on
 * device (round 71). The dead maps are gone.
 */
@HiltViewModel
class CustomCategoriesViewModel @Inject constructor(
    private val repo: CustomCategoryRepository,
    private val conversationRepo: ConversationRepository,
    private val settings: SettingsRepository,
    @ApplicationContext private val context: Context,
    // Relay Pro — filter-rule edits on a linked tablet ride to
    // the hub through the gateway. Default no-op for tests;
    // Hilt injects the real client send manager.
    private val clientSend: ClientSendGateway = NoOpClientSendGateway,
) : ViewModel() {

    /**
     * Round 67 — the verification-code retention (the OTP box's
     * segmented control). The setter mirrors
     * [com.relay.sms.ui.screens.settings.SettingsViewModel
     * .setVerificationCodeRetention], including the purge cancel on
     * Keep — the UI moved here from Settings → Sending, the
     * behaviour did not.
     */
    val retention: StateFlow<VerificationCodeRetention> = settings.flow
        .map { it.sending.verificationCodeRetention }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VerificationCodeRetention.KEEP)

    /**
     * Tablet (client mode): the boxes hide "Delete all
     * messages" — no delete frame to the hub exists, so it
     * would erase only this device's mirrored copies (the
     * handlers gate it off too, as a backstop).
     */
    val isClientMode: StateFlow<Boolean> = settings.flow
        .map { it.mode == DeviceMode.CLIENT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Round 67 — the management screen's single list: built-ins and
     * customs in the user's order, each with its live option states.
     * Built-ins are always present (there is no empty state anymore);
     * a newly created custom appends at the end.
     */
    val items: StateFlow<List<CategoryManageItem>> = combine(
        repo.observeAll(),
        settings.flow,
    ) { customs, appSettings ->
        buildCategoryManageItems(
            customs,
            appSettings.conversations.builtinCategoryNames,
            appSettings.conversations.categoryOrder,
            appSettings.conversations.mutedCategories,
            appSettings.conversations.mutedCustomCategoryIds,
            appSettings.conversations.autoDelete24hCategories,
            appSettings.conversations.autoDelete24hCustomCategoryIds,
            appSettings.conversations.builtinCategoryColors,
            appSettings.conversations.categoryOnlyUnreadKeys,
            appSettings.conversations.categoryHideMutedKeys,
            appSettings.conversations.categoryExcludedConversationIds,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Categories overhaul — every conversation for the details
     * editor's include/exclude lists (title, unread, muted),
     * most recent first.
     */
    val conversations: StateFlow<List<CategoryChatRow>> =
        conversationRepo.observeAll(includeArchived = false)
            .map { rows ->
                rows.filter { !it.inVault && !it.blocked }
                    .sortedByDescending { it.lastMessageAt }
                    .map {
                        CategoryChatRow(
                            id = it.id,
                            title = it.displayName?.takeIf { name -> name.isNotBlank() }
                                ?: it.addresses.firstOrNull()?.raw.orEmpty(),
                            unreadCount = it.unreadCount,
                            muted = it.muted,
                        )
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Categories overhaul — the manually included conversation
     * ids per category storage key (explicit assignments only:
     * the details editor's Include list; classifier-filed chats
     * are not manual includes).
     */
    val includedIdsByKey: StateFlow<Map<String, Set<Long>>> = combine(
        repo.observeAllAssignments(),
        repo.observeAllBuiltinAssignments(),
    ) { customAssignments, builtinAssignments ->
        val byKey = HashMap<String, MutableSet<Long>>()
        for ((categoryId, ids) in customAssignments) {
            byKey.getOrPut("custom:$categoryId") { HashSet() } += ids
        }
        for ((conversationId, categories) in builtinAssignments) {
            for (category in categories) {
                byKey.getOrPut("builtin:${category.name}") { HashSet() } += conversationId
            }
        }
        byKey
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /**
     * Round 72 — a built-in category's conversation ids, resolved
     * AUTHORITATIVELY at call time from fresh first emissions of
     * the conversations and both assignment flows, through the same
     * effective-category computation the list uses (explicit
     * assignments override the classifier — a conversation moved
     * out of OTP is not in OTP's delete set). No single DAO query
     * can answer this: membership is classifier + assignments, so
     * it is computed here instead of stored. The twin for customs
     * is [CustomCategoryRepository.conversationIdsForCategory], a
     * single cross-ref query.
     */
    private suspend fun builtinConversationIdsFor(category: MessageCategory): List<Long> =
        resolveBuiltinCategoryConversationIds(
            conversationRepo,
            repo,
            archived = false,
            category = category,
        )

    /** Round 67 — the built-in boxes' sheet actions (mark / delete / auto-delete). */
    val categoryActions = CategoryActionsHandler(
        repo = conversationRepo,
        settings = settings,
        scope = viewModelScope,
        categoryConversationIds = { category -> builtinConversationIdsFor(category) },
    )

    /** Round 67 — the custom boxes' sheet actions (mark / delete / auto-delete). */
    val customCategoryActions = CustomCategoryActionsHandler(
        repo = conversationRepo,
        settings = settings,
        scope = viewModelScope,
        customCategoryConversationIds = { categoryId ->
            resolveCustomCategoryConversationIds(repo, categoryId, conversationRepo)
        },
    )

    fun create(name: String, colorArgb: Int?) = viewModelScope.launch {
        if (!repo.isCustomCategoriesAllowed()) return@launch
        val id = repo.create(name, colorArgb)
        // The new category appends at the end of the persisted
        // order (the merge would append it anyway, but persisting
        // it keeps the stored order the order on screen).
        val key = CategoryManageKey.Custom(id).storageKey()
        settings.update {
            val order = it.conversations.categoryOrder
            if (key in order) {
                it
            } else {
                it.copy(
                    conversations = it.conversations.copy(categoryOrder = order + key),
                )
            }
        }
        pushManagedToHub(createdLocalId = id)
    }

    fun rename(categoryId: Long, name: String, colorArgb: Int?) = viewModelScope.launch {
        if (!repo.isCustomCategoriesAllowed()) return@launch
        repo.rename(categoryId, name, colorArgb)
    }

    /**
     * Round 67 — renames a BUILT-IN category: only the display name
     * changes (the override in `conversations.builtinCategoryNames`);
     * the classifier still files by the enum, so the behaviour of
     * the category never changes. An empty name clears the override
     * back to the default label.
     */
    fun renameBuiltin(category: MessageCategory, name: String) = viewModelScope.launch {
        // Renaming a built-in is organizing: Pro (2026-12-14).
        if (!repo.isCustomCategoriesAllowed()) return@launch
        val trimmed = name.trim()
        settings.update {
            val names = it.conversations.builtinCategoryNames
            val updated = if (trimmed.isEmpty()) names - category else names + (category to trimmed)
            it.copy(conversations = it.conversations.copy(builtinCategoryNames = updated))
        }
    }

    /**
     * Categories overhaul — the drag-reorder drop: the whole
     * pill order persists (storage keys), and the customs' sort
     * orders follow it so the tab row agrees. On a linked
     * tablet the whole managed set then rides
     * `set_custom_categories` to the hub.
     */
    fun reorderItems(ordered: List<CategoryManageItem>) = viewModelScope.launch {
        // Reordering any category, built-in or custom, is
        // organizing: Pro (Kristin 2026-12-14). The existing
        // order stays as it is on Free.
        if (!repo.isCustomCategoriesAllowed()) return@launch
        settings.update {
            it.copy(
                conversations = it.conversations.copy(
                    categoryOrder = ordered.map { item -> item.key.storageKey() },
                ),
            )
        }
        repo.reorder(
            ordered.mapNotNull { (it.key as? CategoryManageKey.Custom)?.id },
        )
        pushManagedToHub()
    }

    /**
     * Categories overhaul — the full-screen details editor's
     * Save: name, colour, manual include/exclude, only-unread,
     * include-muted, mute notifications and delete-after-24h
     * land together. Manual includes/excludes rewrite each
     * changed conversation's explicit assignment preserving its
     * other categories; an excluded chat also rides the
     * exclusion store (kept out even when the classifier files
     * it here). [defaultName] is the built-in's localized
     * default label: saving it clears the rename override.
     */
    fun saveDetails(item: CategoryManageItem, draft: CategoryDetailsDraft) =
        viewModelScope.launch {
            // Saving organizing edits for ANY category is Pro
            // (2026-12-14). The Free actions in the details
            // screen (mute, mark read, delete all, OTP
            // retention, grandfathered auto-delete off) do not
            // ride this Save — they apply immediately.
            if (!repo.isCustomCategoriesAllowed()) {
                return@launch
            }
            // Delete-after-24h is Pro to ENABLE. Already enabled
            // is grandfathered (keeps purging, can turn off); a
            // free save can never newly switch it on.
            val autoDeleteAllowed = draft.autoDeleteEnabled &&
                (item.autoDeleteEnabled || repo.isCustomCategoriesAllowed())
            val trimmed = draft.name.trim()
            if (trimmed.isEmpty()) return@launch
            when (val key = item.key) {
                is CategoryManageKey.Builtin -> settings.update {
                    val conv = it.conversations
                    val names = if (trimmed == draft.defaultName) {
                        conv.builtinCategoryNames - key.category
                    } else {
                        conv.builtinCategoryNames + (key.category to trimmed)
                    }
                    val colors = if (draft.colorArgb == null) {
                        conv.builtinCategoryColors - key.category
                    } else {
                        conv.builtinCategoryColors + (key.category to draft.colorArgb)
                    }
                    it.copy(
                        conversations = conv.copy(
                            builtinCategoryNames = names,
                            builtinCategoryColors = colors,
                        ),
                    )
                }
                is CategoryManageKey.Custom -> repo.rename(key.id, trimmed, draft.colorArgb)
            }
            applyManualMembership(item, draft)
            val storageKey = item.key.storageKey()
            settings.update {
                val conv = it.conversations
                it.copy(
                    conversations = conv.copy(
                        categoryOnlyUnreadKeys = if (draft.onlyUnread) {
                            conv.categoryOnlyUnreadKeys + storageKey
                        } else {
                            conv.categoryOnlyUnreadKeys - storageKey
                        },
                        categoryHideMutedKeys = if (draft.includeMuted) {
                            conv.categoryHideMutedKeys - storageKey
                        } else {
                            conv.categoryHideMutedKeys + storageKey
                        },
                        categoryExcludedConversationIds = if (draft.excludedIds.isEmpty()) {
                            conv.categoryExcludedConversationIds - storageKey
                        } else {
                            conv.categoryExcludedConversationIds +
                                (storageKey to draft.excludedIds)
                        },
                        mutedCategories = when {
                            item.builtin == null -> conv.mutedCategories
                            draft.muted -> conv.mutedCategories + item.builtin
                            else -> conv.mutedCategories - item.builtin
                        },
                        mutedCustomCategoryIds = when (val key = item.key) {
                            is CategoryManageKey.Builtin -> conv.mutedCustomCategoryIds
                            is CategoryManageKey.Custom -> if (draft.muted) {
                                conv.mutedCustomCategoryIds + key.id
                            } else {
                                conv.mutedCustomCategoryIds - key.id
                            }
                        },
                        autoDelete24hCategories = when {
                            item.builtin == null -> conv.autoDelete24hCategories
                            autoDeleteAllowed ->
                                conv.autoDelete24hCategories + item.builtin
                            else -> conv.autoDelete24hCategories - item.builtin
                        },
                        autoDelete24hCustomCategoryIds = when (val key = item.key) {
                            is CategoryManageKey.Builtin ->
                                conv.autoDelete24hCustomCategoryIds
                            is CategoryManageKey.Custom -> if (autoDeleteAllowed) {
                                conv.autoDelete24hCustomCategoryIds + key.id
                            } else {
                                conv.autoDelete24hCustomCategoryIds - key.id
                            }
                        },
                    ),
                )
            }
            pushManagedToHub()
        }

    /** The include/exclude half of [saveDetails]. */
    private suspend fun applyManualMembership(
        item: CategoryManageItem,
        draft: CategoryDetailsDraft,
    ) {
        val storageKey = item.key.storageKey()
        val before = includedIdsByKey.value[storageKey].orEmpty()
        val changed = (draft.includedIds - before) + (before - draft.includedIds) +
            draft.excludedIds.intersect(before)
        for (conversationId in changed) {
            val builtins = repo.observeBuiltinAssignmentsForConversation(conversationId)
                .first()
                .toMutableSet()
            val customs = repo.observeCategoryIdsForConversation(conversationId)
                .first()
                .toMutableList()
            val include = conversationId in draft.includedIds
            when (val key = item.key) {
                is CategoryManageKey.Builtin ->
                    if (include) builtins += key.category else builtins -= key.category
                is CategoryManageKey.Custom ->
                    if (include) {
                        if (key.id !in customs) customs += key.id
                    } else {
                        customs -= key.id
                    }
            }
            repo.setExplicitAssignment(conversationId, builtins, customs)
        }
    }

    /**
     * Client mode: the hub owns the category set, so the whole
     * managed set rides `set_custom_categories` after a local
     * edit and the hub's `custom_categories` broadcast replaces
     * the local mirror — the convergence path, like the filter
     * rules. Hub mode: the categories collector broadcasts the
     * change itself, nothing to send.
     */
    private suspend fun pushManagedToHub(createdLocalId: Long? = null) {
        if (!clientSend.isClientMode()) return
        val conv = settings.flow.first().conversations
        val currentItems = buildCategoryManageItems(
            repo.observeAll().first(),
            conv.builtinCategoryNames,
            conv.categoryOrder,
            conv.mutedCategories,
            conv.mutedCustomCategoryIds,
            conv.autoDelete24hCategories,
            conv.autoDelete24hCustomCategoryIds,
            conv.builtinCategoryColors,
            conv.categoryOnlyUnreadKeys,
            conv.categoryHideMutedKeys,
            conv.categoryExcludedConversationIds,
        )
        val included = includedIdsByKey.value
        clientSend.setCustomCategories(
            currentItems.map { item ->
                val storageKey = item.key.storageKey()
                ManagedCategorySync(
                    builtin = item.builtin,
                    customId = (item.key as? CategoryManageKey.Custom)?.id
                        ?.takeIf { it != createdLocalId },
                    clientId = if (
                        (item.key as? CategoryManageKey.Custom)?.id == createdLocalId
                    ) {
                        "local-$createdLocalId"
                    } else {
                        null
                    },
                    name = item.name ?: item.builtin?.let { builtinEnglishLabel(it) }
                        .orEmpty(),
                    colorArgb = item.colorArgb,
                    onlyUnread = item.onlyUnread,
                    includeMuted = item.includeMuted,
                    muted = item.muted,
                    includedIds = included[storageKey].orEmpty().toList(),
                    excludedIds = item.excludedConversationIds.toList(),
                )
            },
        )
    }

    /**
     * Deletes the category. Its conversations are NOT deleted — the
     * join rows cascade away and the conversations simply lose the
     * category (see [CustomCategoryRepository.delete]). The order
     * key drops with it.
     */
    fun delete(categoryId: Long) = viewModelScope.launch {
        if (!repo.isCustomCategoriesAllowed()) return@launch
        repo.delete(categoryId)
        val key = CategoryManageKey.Custom(categoryId).storageKey()
        settings.update {
            it.copy(
                conversations = it.conversations.copy(
                    categoryOrder = it.conversations.categoryOrder - key,
                    mutedCustomCategoryIds = it.conversations.mutedCustomCategoryIds - categoryId,
                    autoDelete24hCustomCategoryIds =
                    it.conversations.autoDelete24hCustomCategoryIds - categoryId,
                    categoryOnlyUnreadKeys =
                    it.conversations.categoryOnlyUnreadKeys - key,
                    categoryHideMutedKeys =
                    it.conversations.categoryHideMutedKeys - key,
                    categoryExcludedConversationIds =
                    it.conversations.categoryExcludedConversationIds - key,
                ),
            )
        }
        pushManagedToHub()
    }

    /**
     * Round 67 — flips one box's mute: the built-in enum set for a
     * built-in, the custom id set for a custom category. The twin of
     * the tab long-press mute, same stored entries. Mute stays
     * Free (2026-12-14): the details screen calls this immediately
     * on Free, where the organizing Save is gated, and a linked
     * tablet pushes the managed set so the hub agrees.
     */
    fun toggleMute(item: CategoryManageItem) = viewModelScope.launch {
        settings.update {
            val conversations = it.conversations
            when (val key = item.key) {
                is CategoryManageKey.Builtin -> {
                    val muted = if (key.category in conversations.mutedCategories) {
                        conversations.mutedCategories - key.category
                    } else {
                        conversations.mutedCategories + key.category
                    }
                    it.copy(conversations = conversations.copy(mutedCategories = muted))
                }
                is CategoryManageKey.Custom -> {
                    val muted = if (key.id in conversations.mutedCustomCategoryIds) {
                        conversations.mutedCustomCategoryIds - key.id
                    } else {
                        conversations.mutedCustomCategoryIds + key.id
                    }
                    it.copy(
                        conversations = conversations.copy(mutedCustomCategoryIds = muted),
                    )
                }
            }
        }
        pushManagedToHub()
    }

    /**
     * Round 67 — flips one box's delete-after-24h: the built-in enum
     * set for a built-in, the custom id set for a custom category.
     * Same stored entries the worker's purge reads. Enabling
     * is Relay Pro; already-enabled is grandfathered and
     * turning off is always allowed.
     */
    fun toggleAutoDelete(item: CategoryManageItem) = viewModelScope.launch {
        if (!item.autoDeleteEnabled && !repo.isCustomCategoriesAllowed()) {
            return@launch
        }
        settings.update {
            val conversations = it.conversations
            when (val key = item.key) {
                is CategoryManageKey.Builtin -> {
                    val enabled = if (key.category in conversations.autoDelete24hCategories) {
                        conversations.autoDelete24hCategories - key.category
                    } else {
                        conversations.autoDelete24hCategories + key.category
                    }
                    it.copy(
                        conversations = conversations.copy(autoDelete24hCategories = enabled),
                    )
                }
                is CategoryManageKey.Custom -> {
                    val enabled = if (key.id in conversations.autoDelete24hCustomCategoryIds) {
                        conversations.autoDelete24hCustomCategoryIds - key.id
                    } else {
                        conversations.autoDelete24hCustomCategoryIds + key.id
                    }
                    it.copy(
                        conversations = conversations.copy(
                            autoDelete24hCustomCategoryIds = enabled,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Round 67 — one box's "Mark all as read": every conversation of
     * the category goes through the same mark-read path as opening a
     * thread. Delegates to the list's handlers, so the behaviour is
     * exactly the tab long-press sheet's.
     */
    fun markAllRead(item: CategoryManageItem) {
        when (val key = item.key) {
            is CategoryManageKey.Builtin -> categoryActions.markCategoryAsRead(key.category)
            is CategoryManageKey.Custom -> customCategoryActions.markCustomCategoryAsRead(key.id)
        }
    }

    /**
     * Round 67 — one box's "Delete all messages" (after its
     * confirmation popup): every message of every conversation in
     * the category is deleted. The conversations themselves stay
     * and the category is NOT deleted — only emptied. Delegates to
     * the list's handlers.
     */
    fun deleteAllMessages(item: CategoryManageItem) {
        when (val key = item.key) {
            is CategoryManageKey.Builtin -> categoryActions.deleteAllMessagesInCategory(key.category)
            is CategoryManageKey.Custom ->
                customCategoryActions.deleteAllMessagesInCustomCategory(key.id)
        }
    }

    /**
     * Round 67 — the OTP box's retention setter (moved here with the
     * UI from Settings → Sending): choosing Keep also cancels the
     * pending one-shot purges.
     */
    // -- Relay Pro: custom filter rules -----------------------------

    /** The filter rules, in creation order (first match wins). */
    val filterRules: StateFlow<List<CustomFilterRule>> = repo.observeFilterRules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The custom categories a rule can target (the editor's list). */
    val customCategories: StateFlow<List<CustomCategory>> = repo.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Whether Pro is active (authoring rules is Pro; see below). */
    val isPro: StateFlow<Boolean> = ProEntitlement.state
        .map { it.pro }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Creates ([CustomFilterRule.id] 0) or replaces one rule.
     * Authoring is Pro: without it the save is refused here as
     * well as dimmed in the UI, so no path creates or edits a
     * rule for free. On Free the rules are kept but disabled
     * and stop filing; deleting is the only free action.
     */
    fun saveFilterRule(rule: CustomFilterRule) = viewModelScope.launch {
        if (!repo.isCustomCategoriesAllowed()) return@launch
        val trimmed = rule.copy(matchValue = rule.matchValue.trim())
        if (trimmed.matchValue.isEmpty()) return@launch
        if (trimmed.id == 0L) {
            repo.createFilterRule(trimmed)
        } else {
            repo.updateFilterRule(trimmed)
        }
        pushFilterRulesToHub()
    }

    /**
     * Flips one rule on or off. Pro only: on Free the rules are
     * already disabled and can only be deleted, so no toggle
     * path runs without Pro.
     */
    fun setFilterRuleEnabled(rule: CustomFilterRule, enabled: Boolean) =
        viewModelScope.launch {
            if (!repo.isCustomCategoriesAllowed()) return@launch
            repo.updateFilterRule(rule.copy(enabled = enabled))
            pushFilterRulesToHub()
        }

    /** Deletes one rule. Always allowed, Pro or not. */
    fun deleteFilterRule(rule: CustomFilterRule) = viewModelScope.launch {
        repo.deleteFilterRule(rule.id)
        pushFilterRulesToHub()
    }

    /**
     * Client mode: the hub owns the rule set, so the whole set
     * rides `set_custom_filter_rules` after a local edit and the
     * hub's `custom_categories` broadcast (with `filter_rules`)
     * replaces the local mirror — the convergence path. Offline
     * or refused, the local edit stands only until the next
     * broadcast overwrites it; it never silently diverges
     * forever. Hub mode: the categories collector broadcasts
     * the change itself, nothing to send.
     */
    private suspend fun pushFilterRulesToHub() {
        if (!clientSend.isClientMode()) return
        clientSend.setCustomFilterRules(repo.observeFilterRules().first())
    }

    fun setVerificationCodeRetention(retention: VerificationCodeRetention) {
        viewModelScope.launch {
            settings.update {
                it.copy(sending = it.sending.copy(verificationCodeRetention = retention))
            }
            if (retention == VerificationCodeRetention.KEEP) {
                VerificationCodePurgeWorker.cancelAll(context)
            }
        }
    }
}

/**
 * Round 67 — the management screen's boxes, in the user's merged
 * order (see [mergeCategoryOrder]): one per built-in filter category
 * (with its rename override, if any) plus one per custom category.
 * A renamed built-in carries its description sub-text, so a bad
 * rename does not hide which category it is. Pure, so the ordering
 * and the option states are unit-testable without a ViewModel.
 */
internal fun buildCategoryManageItems(
    customCategories: List<CustomCategory>,
    builtinNames: Map<MessageCategory, String>,
    persistedKeys: List<String>,
    mutedCategories: Set<MessageCategory>,
    mutedCustomIds: Set<Long>,
    autoDeleteCategories: Set<MessageCategory>,
    autoDeleteCustomIds: Set<Long>,
    builtinColors: Map<MessageCategory, Int> = emptyMap(),
    onlyUnreadKeys: Set<String> = emptySet(),
    hideMutedKeys: Set<String> = emptySet(),
    excludedByKey: Map<String, Set<Long>> = emptyMap(),
): List<CategoryManageItem> {
    val customById = customCategories.associateBy { it.id }
    return mergeCategoryOrder(persistedKeys, customCategories).mapNotNull { key ->
        when (key) {
            is CategoryManageKey.Builtin -> {
                val override = builtinNames[key.category]
                CategoryManageItem(
                    key = key,
                    builtin = key.category,
                    name = override,
                    descriptionRes = override?.let { builtinCategoryDescriptionRes(key.category) },
                    colorArgb = builtinColors[key.category],
                    muted = key.category in mutedCategories,
                    autoDeleteEnabled = key.category in autoDeleteCategories,
                    isOtp = key.category == MessageCategory.OTP,
                    canDelete = false,
                    onlyUnread = key.storageKey() in onlyUnreadKeys,
                    includeMuted = key.storageKey() !in hideMutedKeys,
                    excludedConversationIds = excludedByKey[key.storageKey()].orEmpty(),
                )
            }
            is CategoryManageKey.Custom -> {
                val custom = customById[key.id] ?: return@mapNotNull null
                CategoryManageItem(
                    key = key,
                    builtin = null,
                    name = custom.name,
                    descriptionRes = null,
                    colorArgb = custom.colorArgb,
                    muted = key.id in mutedCustomIds,
                    autoDeleteEnabled = key.id in autoDeleteCustomIds,
                    isOtp = false,
                    canDelete = true,
                    onlyUnread = key.storageKey() in onlyUnreadKeys,
                    includeMuted = key.storageKey() !in hideMutedKeys,
                    excludedConversationIds = excludedByKey[key.storageKey()].orEmpty(),
                )
            }
        }
    }
}

/** Categories overhaul — one chat row in the details editor's lists. */
data class CategoryChatRow(
    val id: Long,
    val title: String,
    val unreadCount: Int,
    val muted: Boolean,
)

/**
 * Categories overhaul — the details editor's draft, saved whole
 * by [CustomCategoriesViewModel.saveDetails]. [defaultName] is
 * the built-in's localized default label (null for customs):
 * saving it clears the rename override instead of freezing it.
 */
data class CategoryDetailsDraft(
    val name: String,
    val defaultName: String?,
    val colorArgb: Int?,
    val includedIds: Set<Long>,
    val excludedIds: Set<Long>,
    val onlyUnread: Boolean,
    val includeMuted: Boolean,
    val muted: Boolean,
    val autoDeleteEnabled: Boolean,
)

/** The desktop contract's default English label for a built-in. */
internal fun builtinEnglishLabel(category: MessageCategory): String = when (category) {
    MessageCategory.PERSONAL -> "Personal"
    MessageCategory.OTP -> "OTP"
    MessageCategory.PROMOTIONAL -> "Promotional"
    MessageCategory.TRANSACTIONS -> "Transactions"
    MessageCategory.OTHER -> "Other"
}
