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
 * delete. The paid gate is checked on create only (hook point 1) —
 * the screen itself is gate-checked at its entry points (the tab
 * row's Manage pill and the Settings row), and rename / move /
 * delete create nothing.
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
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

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
    }

    fun rename(categoryId: Long, name: String, colorArgb: Int?) = viewModelScope.launch {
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
        val trimmed = name.trim()
        settings.update {
            val names = it.conversations.builtinCategoryNames
            val updated = if (trimmed.isEmpty()) names - category else names + (category to trimmed)
            it.copy(conversations = it.conversations.copy(builtinCategoryNames = updated))
        }
    }

    /**
     * Round 67 — moves one box one step up (`direction = -1`) or
     * down (`+1`) in the single merged order. The persisted key
     * list swaps; when the swapped neighbour is also a custom
     * category, the sort orders swap too (via [repo.move]), so the
     * tab row — which orders customs by sort order — follows the
     * move. A move past a built-in needs no sort-order change: the
     * custom's order among customs is unchanged.
     */
    fun moveItem(item: CategoryManageItem, direction: Int) = viewModelScope.launch {
        val current = items.value.map { it.key }
        val index = current.indexOf(item.key)
        val neighbour = if (direction < 0) index - 1 else index + 1
        if (index < 0 || neighbour !in current.indices) return@launch
        val first = current[index]
        val second = current[neighbour]
        if (first is CategoryManageKey.Custom && second is CategoryManageKey.Custom) {
            repo.move(first.id, up = direction < 0)
        }
        val swapped = current.toMutableList().also {
            it[index] = second
            it[neighbour] = first
        }
        settings.update {
            it.copy(
                conversations = it.conversations.copy(
                    categoryOrder = swapped.map { key -> key.storageKey() },
                ),
            )
        }
    }

    /**
     * Deletes the category. Its conversations are NOT deleted — the
     * join rows cascade away and the conversations simply lose the
     * category (see [CustomCategoryRepository.delete]). The order
     * key drops with it.
     */
    fun delete(categoryId: Long) = viewModelScope.launch {
        repo.delete(categoryId)
        val key = CategoryManageKey.Custom(categoryId).storageKey()
        settings.update {
            it.copy(
                conversations = it.conversations.copy(
                    categoryOrder = it.conversations.categoryOrder - key,
                    mutedCustomCategoryIds = it.conversations.mutedCustomCategoryIds - categoryId,
                    autoDelete24hCustomCategoryIds =
                    it.conversations.autoDelete24hCustomCategoryIds - categoryId,
                ),
            )
        }
    }

    /**
     * Round 67 — flips one box's mute: the built-in enum set for a
     * built-in, the custom id set for a custom category. The twin of
     * the tab long-press mute, same stored entries.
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
    }

    /**
     * Round 67 — flips one box's delete-after-24h: the built-in enum
     * set for a built-in, the custom id set for a custom category.
     * Same stored entries the worker's purge reads.
     */
    fun toggleAutoDelete(item: CategoryManageItem) = viewModelScope.launch {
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
     * rule for free. Disabling and deleting stay free (below),
     * and existing rules keep filing after a lapse.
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
     * Flips one rule on or off. Switching OFF is always allowed
     * (a lapsed user can stop a rule); switching ON is authoring
     * and needs Pro.
     */
    fun setFilterRuleEnabled(rule: CustomFilterRule, enabled: Boolean) =
        viewModelScope.launch {
            if (enabled && !repo.isCustomCategoriesAllowed()) return@launch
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
                    colorArgb = null,
                    muted = key.category in mutedCategories,
                    autoDeleteEnabled = key.category in autoDeleteCategories,
                    isOtp = key.category == MessageCategory.OTP,
                    canDelete = false,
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
                )
            }
        }
    }
}
