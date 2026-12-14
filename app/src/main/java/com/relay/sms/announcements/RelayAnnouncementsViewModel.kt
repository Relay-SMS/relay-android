/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.domain.announcements.RelayAnnouncement
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.RelayAnnouncementsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * State holder for Relay Official: the list row summary, the
 * view-only thread, and the normal-conversation controls (mute,
 * category, block, delete). Seeding the built-in catalog is
 * triggered from the main conversation list opening — purely
 * local, idempotent, no network.
 */
@HiltViewModel
class RelayAnnouncementsViewModel @Inject constructor(
    private val repository: RelayAnnouncementsRepository,
) : ViewModel() {

    val summary: StateFlow<RelayAnnouncementsSummary?> = repository.observeSummary()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val announcements: StateFlow<List<RelayAnnouncement>> =
        repository.observeAnnouncements()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Main list opened: seed the built-in catalog (local, idempotent). */
    fun seedBuiltInAnnouncements() {
        viewModelScope.launch { repository.seedBuiltInAnnouncements() }
    }

    /** Thread opened: everything visible is read. */
    fun markAllRead() {
        viewModelScope.launch { repository.markAllRead() }
    }

    /** Deletes the conversation; deleted announcements never reappear. */
    fun deleteConversation() {
        viewModelScope.launch { repository.deleteConversation() }
    }

    /** Mute/Unmute, like a normal conversation. */
    fun setMuted(muted: Boolean) {
        viewModelScope.launch { repository.setMuted(muted) }
    }

    /** Block/Unblock, like a normal conversation. */
    fun setBlocked(blocked: Boolean) {
        viewModelScope.launch { repository.setBlocked(blocked) }
    }

    /**
     * Moves Relay Official to a category: a built-in OR a custom
     * category, single assignment like a note (both null =
     * Personal). Assigning is organizing: Pro (Kristin
     * 2026-12-14); the row prompts instead on Free, and this is
     * the backstop so no path assigns for free.
     */
    fun setCategory(category: MessageCategory?, customCategoryId: Long?) {
        viewModelScope.launch {
            if (!ProEntitlement.isPro) return@launch
            repository.setCategory(category, customCategoryId)
        }
    }
}
