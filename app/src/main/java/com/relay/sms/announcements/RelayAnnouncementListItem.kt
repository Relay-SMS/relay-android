/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.core.ext.foldForSearch
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.ui.screens.conversations.ConversationListItem
import com.relay.sms.ui.screens.conversations.trierListItems

/**
 * Relay Official — a dangling custom-category id (the category was
 * deleted) reads as no category, so the row falls back to Personal
 * instead of vanishing from every tab: the note rule.
 */
internal fun RelayAnnouncementsSummary.sanitizedCustomCategory(
    knownCustomCategoryIds: Set<Long>,
): RelayAnnouncementsSummary =
    if (customCategoryId != null && customCategoryId !in knownCustomCategoryIds) {
        copy(customCategoryId = null)
    } else {
        this
    }

/**
 * Relay Official — where the row may appear in the ACTIVE list:
 * All, plus its one assigned category (Personal by default; a
 * built-in or a custom category, mutually exclusive like a note),
 * never another category, never the archived list, and never while
 * blocked (a blocked Relay Official sits in the Blocked section
 * instead, like a blocked conversation — see
 * [announcementBlockedListItem]). While searching it matches on
 * "Relay Official" and on the newest announcement's title,
 * accent-insensitively like the conversation search.
 */
internal fun announcementVisibleInList(
    summary: RelayAnnouncementsSummary,
    archived: Boolean,
    selectedCategory: MessageCategory?,
    selectedCustomCategoryId: Long?,
    query: String,
): Boolean {
    if (archived || summary.blocked || !summary.hasAnnouncements) return false
    val inSelection = when {
        selectedCustomCategoryId != null ->
            summary.customCategoryId == selectedCustomCategoryId
        selectedCategory == null -> true
        else -> summary.effectiveBuiltinCategory == selectedCategory
    }
    if (!inSelection) return false
    val folded = query.trim().foldForSearch()
    if (folded.isEmpty()) return true
    return "relay official".contains(folded) ||
        summary.preview.foldForSearch().contains(folded)
}

/**
 * Relay Official — collects the summary (its own flow: the UiState
 * combine is at the 5-arg typed limit, and this row is not a
 * conversation), seeds the built-in catalog on main-list open
 * (local and idempotent; the archived list never seeds), and
 * decides whether the row joins this list
 * ([announcementVisibleInList]).
 */
@Composable
internal fun announcementListItem(
    viewModel: RelayAnnouncementsViewModel,
    archived: Boolean,
    selectedCategory: MessageCategory?,
    selectedCustomCategoryId: Long?,
    query: String,
    knownCustomCategoryIds: Set<Long> = emptySet(),
): ConversationListItem.AnnouncementItem? {
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    LaunchedEffect(archived) {
        if (!archived) viewModel.seedBuiltInAnnouncements()
    }
    return summary
        ?.sanitizedCustomCategory(knownCustomCategoryIds)
        ?.takeIf {
            announcementVisibleInList(
                summary = it,
                archived = archived,
                selectedCategory = selectedCategory,
                selectedCustomCategoryId = selectedCustomCategoryId,
                query = query,
            )
        }
        ?.let { ConversationListItem.AnnouncementItem(it) }
}

/**
 * Relay Official — the blocked row for the list's Blocked section,
 * or null while not blocked. This is the unblock path, consistent
 * with blocked conversations: the row stays at the bottom of the
 * main list under "Blocked" (name + "Blocked" only), tap opens the
 * thread (details reachable, Unblock there), long-press offers
 * Unblock/Delete. It shows even with no visible announcements
 * (deleted while blocked / seeding suppressed), so blocking is
 * never a one-way door. Never in the archived list.
 */
@Composable
internal fun announcementBlockedListItem(
    viewModel: RelayAnnouncementsViewModel,
    archived: Boolean,
): RelayAnnouncementsSummary? {
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    return summary?.takeIf { !archived && it.blocked }
}

/** Relay Official — folds the row into the merged list sort. */
internal fun mergeAnnouncementItem(
    items: List<ConversationListItem>,
    announcementItem: ConversationListItem.AnnouncementItem?,
    sortMode: com.relay.sms.domain.settings.SortMode,
): List<ConversationListItem> = if (announcementItem == null) {
    items
} else {
    trierListItems(items + announcementItem, sortMode)
}

/**
 * Relay Official — neither row (active nor blocked) is present, so
 * the list's empty state may show. Extracted: ConversationsScreen
 * sits at the Detekt complexity ceiling.
 */
internal fun announcementRowsAbsent(
    activeItem: ConversationListItem.AnnouncementItem?,
    blockedSummary: RelayAnnouncementsSummary?,
): Boolean = activeItem == null && blockedSummary == null

/**
 * Relay Official — the Blocked section shows while any conversation
 * is blocked or Relay Official is. Extracted for the same reason
 * as [announcementRowsAbsent].
 */
internal fun showBlockedSection(
    hasBlockedConversations: Boolean,
    blockedSummary: RelayAnnouncementsSummary?,
): Boolean = hasBlockedConversations || blockedSummary != null
