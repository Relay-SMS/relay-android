/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.model

/**
 * A bounded slice of a conversation: the [messages] currently loaded, ordered oldest-first, plus
 * enough context for the UI to describe what it is *not* showing.
 *
 * [totalCount], [firstMessageAt] and [lastMessageAt] describe the **whole** thread, not the loaded
 * window — the conversation info panel would otherwise report the window's own bounds as the
 * conversation's.
 *
 * @property messages the loaded window, oldest first — the order the thread renders in.
 * @property totalCount every displayable message in the thread, window included.
 * @property hasMore whether older messages exist beyond the window.
 * @property hasMoreNewer whether newer messages exist beyond the window
 *   (only an anchored jump window can leave newer messages unloaded; the
 *   tail window always ends at the newest message).
 * @property firstMessageAt timestamp of the oldest message in the thread, null when empty.
 * @property lastMessageAt timestamp of the newest message in the thread, null when empty.
 */
data class MessageWindow(
    val messages: List<Message> = emptyList(),
    val totalCount: Int = 0,
    val hasMore: Boolean = false,
    val hasMoreNewer: Boolean = false,
    val firstMessageAt: Long? = null,
    val lastMessageAt: Long? = null,
)

/**
 * Feedback round 5 — which slice of a thread
 * [com.relay.sms.domain.repository.ConversationRepository.observeMessagesWindow]
 * loads. The tail is the default view; [Around] is the detour a search jump
 * takes to a match in old, unloaded history — the window is centred on that
 * message, with context on BOTH sides, instead of loading the whole thread.
 * (It used to END at the match: the highlight/flash landed, scrolling up
 * worked, but nothing below the match was loaded, so scrolling down for
 * context hit a wall — Kristin 2026-12-12.)
 */
sealed interface MessageWindowSpec {
    /** The [limit] most recent messages — the default tail window. */
    data class Tail(val limit: Int) : MessageWindowSpec

    /**
     * The [olderLimit] most recent messages ending at (and including) the
     * message [anchorId] (dated [anchorDate]), plus the [newerLimit]
     * messages after it. Both sides page independently as the user scrolls
     * away from the anchor in either direction.
     */
    data class Around(
        val anchorId: Long,
        val anchorDate: Long,
        val olderLimit: Int,
        val newerLimit: Int,
    ) : MessageWindowSpec
}
