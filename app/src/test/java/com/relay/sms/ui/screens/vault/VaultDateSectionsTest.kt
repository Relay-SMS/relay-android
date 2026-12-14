/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.vault

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.settings.SortMode
import com.relay.sms.ui.screens.conversations.ConversationListItem
import com.relay.sms.ui.screens.conversations.shouldGroupByDate
import com.relay.sms.ui.screens.conversations.splitPinnedSections
import org.junit.jupiter.api.Test

/**
 * Date labels (2026-12-09) — the Vault list merges conversations
 * and notes in main-list order and groups under the same
 * Pinned / Today / Yesterday sections: pinned rows split out,
 * date grouping applies on the date sort outside search, and
 * searching or unread-first keeps the list flat.
 */
class VaultDateSectionsTest {

    private fun conversation(id: Long, at: Long, pinned: Boolean = false) = Conversation(
        id = id,
        threadId = id,
        addresses = emptyList(),
        displayName = "c$id",
        lastMessageAt = at,
        lastMessagePreview = null,
        unreadCount = 0,
        pinned = pinned,
        archived = false,
        muted = false,
        inVault = true,
        draft = null,
    )

    private fun note(id: Long, at: Long?, pinned: Boolean = false, createdAt: Long = 0L) = Note(
        id = id,
        uuid = "note-$id",
        title = "n$id",
        createdAt = createdAt,
        updatedAt = createdAt,
        lastMessageAt = at,
        lastMessagePreview = null,
        draft = null,
        pinned = pinned,
        archived = false,
        bubbleColorArgb = null,
    )

    private fun List<ConversationListItem>.tags(): List<String> = map {
        when (it) {
            is ConversationListItem.ConversationItem -> "c${it.conversation.id}"
            is ConversationListItem.NoteItem -> "n${it.note.id}"
            is ConversationListItem.AnnouncementItem -> "relay"
        }
    }

    @Test
    fun `vault conversations and notes interleave by recency`() {
        val items = vaultListItems(
            conversations = listOf(conversation(1, at = 300), conversation(3, at = 200)),
            notes = listOf(note(2, at = 250)),
            sortMode = SortMode.DATE,
        )

        assertThat(items.tags()).containsExactly("c1", "n2", "c3").inOrder()
    }

    @Test
    fun `pinned vault rows split into the pinned section`() {
        val items = vaultListItems(
            conversations = listOf(
                conversation(1, at = 300),
                conversation(3, at = 200, pinned = true),
            ),
            notes = listOf(note(2, at = 250, pinned = true)),
            sortMode = SortMode.DATE,
        )

        val (pinned, other) = splitPinnedSections(items, searching = false)

        assertThat(pinned.tags()).containsExactly("n2", "c3").inOrder()
        assertThat(other.tags()).containsExactly("c1").inOrder()
    }

    @Test
    fun `searching keeps the vault list flat`() {
        val items = vaultListItems(
            conversations = listOf(conversation(1, at = 300, pinned = true)),
            notes = emptyList(),
            sortMode = SortMode.DATE,
        )

        val (pinned, other) = splitPinnedSections(items, searching = true)

        assertThat(pinned).isEmpty()
        assertThat(other.tags()).containsExactly("c1").inOrder()
        assertThat(shouldGroupByDate(searching = true, SortMode.DATE)).isFalse()
    }

    @Test
    fun `date grouping follows the shared sort mode`() {
        assertThat(shouldGroupByDate(searching = false, SortMode.DATE)).isTrue()
        assertThat(shouldGroupByDate(searching = false, SortMode.UNREAD_FIRST)).isFalse()
    }
}
