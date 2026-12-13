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
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.SortMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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
    private val settings: SettingsRepository,
) : ViewModel() {
    val sortMode: StateFlow<SortMode> = settings.flow
        .map { it.conversations.sortMode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), SortMode.DATE)

    val isClientMode: StateFlow<Boolean> = settings.flow
        .map { it.mode == DeviceMode.CLIENT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    /**
     * The opt-in bottom tabs (Kristin 2026-12-13, both off by
     * default) for the Vault/Scheduled screens' bottom menu —
     * the list reads them from its own state. Initial false is
     * the default, so a tab never flashes in before the first
     * settings emission.
     */
    val showVaultTab: StateFlow<Boolean> = settings.flow
        .map { it.conversations.showVaultTab }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val showScheduledTab: StateFlow<Boolean> = settings.flow
        .map { it.conversations.showScheduledTab }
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
