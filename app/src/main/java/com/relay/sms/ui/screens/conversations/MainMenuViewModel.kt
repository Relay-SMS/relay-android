/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.SortMode
import com.relay.sms.ui.components.vaultScheduledTabVisibility
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Morning bundle 2026-12-02 — the main screen's 3-dot menu state
 * for the Vault and Scheduled search pills, which now carry the
 * same menu as the conversation list (Kristin). The list screen
 * keeps reading these from its own ViewModel; this small VM gives
 * the other two tabs the same sort mode, client-mode gate,
 * mark-all-read and sort persistence without duplicating them in
 * each screen's ViewModel.
 */
@HiltViewModel
class MainMenuViewModel @Inject constructor(
    private val repo: ConversationRepository,
    private val notes: NoteRepository,
    private val scheduled: ScheduledMessageRepository,
    private val settings: SettingsRepository,
) : ViewModel() {
    val sortMode: StateFlow<SortMode> = settings.flow
        .map { it.conversations.sortMode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), SortMode.DATE)

    val isClientMode: StateFlow<Boolean> = settings.flow
        .map { it.mode == DeviceMode.CLIENT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    /**
     * Vault / Scheduled bottom-tab visibility (Kristin
     * 2026-12-13): one show-when-empty toggle, non-empty
     * auto-shows — Pro individually, Free both together (see
     * [vaultScheduledTabVisibility]). Vault content is
     * conversations OR notes; Scheduled content is the
     * visible pending+failed count. Initial false/false, so
     * a tab never flashes in before the first emission.
     */
    private val tabVisibility: StateFlow<Pair<Boolean, Boolean>> = combine(
        settings.flow.map { it.conversations.showVaultScheduledWhenEmpty },
        repo.observeVaultCount(),
        notes.observeVaultNotes().map { it.isNotEmpty() },
        scheduled.observeVisibleCount(),
        ProEntitlement.state.map { it.pro },
    ) { showWhenEmpty, vaultConversations, vaultNotes, scheduledCount, isPro ->
        vaultScheduledTabVisibility(
            showWhenEmpty = showWhenEmpty,
            vaultHasContent = vaultConversations > 0 || vaultNotes,
            scheduledHasContent = scheduledCount > 0,
            isPro = isPro,
        )
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false to false)

    val showVaultTab: StateFlow<Boolean> = tabVisibility
        .map { it.first }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val showScheduledTab: StateFlow<Boolean> = tabVisibility
        .map { it.second }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    /** Same delegation as [ConversationsViewModel.markAllAsRead]. */
    fun markAllAsRead() {
        viewModelScope.launch { repo.markAllRead() }
    }

    /** Same persistence as [ConversationsViewModel.setSortMode]. */
    fun setSortMode(mode: SortMode) = viewModelScope.launch {
        settings.update { it.copy(conversations = it.conversations.copy(sortMode = mode)) }
    }
}
