/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

/**
 * Round 70 — the index mapping between the note thread's chronological
 * entry list and the reversed LazyColumn that renders it.
 *
 * The note list is bottom-anchored (`reverseLayout = true`, the thread's
 * round-43 shape): the LazyColumn holds the entries newest-first, so
 * LazyColumn index 0 is the bottom of the note (the newest entry) and
 * the highest index is the oldest loaded entry. `state.messages` stays
 * chronological (oldest first, as the window query returns it), so every
 * scroll target and every visible-item lookup converts between the two
 * orderings through here — one place, so the conversion cannot drift
 * between the new-entry scroll, the pin jump and the auto-load trigger.
 *
 * Notes have no leading items (no typing row, no trailing E2E notice
 * item), so there is no leading-item shift to carry: the newest entry
 * is always LazyColumn index 0. That is the whole difference from
 * [com.relay.sms.ui.screens.thread.ThreadListIndexing].
 *
 * Pure Kotlin, no Android APIs — fully unit testable (see
 * [NoteListIndexingTest]).
 */
object NoteListIndexing {

    /**
     * LazyColumn index of the entry at chronological [chronoIndex]
     * (its position in `state.messages`, oldest first) in a window of
     * [messageCount] entries.
     */
    fun lazyIndexForMessage(chronoIndex: Int, messageCount: Int): Int =
        messageCount - 1 - chronoIndex

    /**
     * Chronological index of the entry at LazyColumn [lazyIndex], or
     * null when the index is past the end of the list (or negative).
     */
    fun chronoIndexForLazy(lazyIndex: Int, messageCount: Int): Int? {
        if (lazyIndex < 0 || lazyIndex >= messageCount) return null
        return messageCount - 1 - lazyIndex
    }

    /**
     * Whether the list sits at the bottom (the newest entry is
     * visible): the lowest visible LazyColumn index is 0 — or there
     * is no visible item yet (first paint). [firstVisibleLazyIndex]
     * is the lowest index in `layoutInfo.visibleItemsInfo`, or null
     * when nothing is laid out.
     */
    fun isAtBottom(firstVisibleLazyIndex: Int?): Boolean =
        firstVisibleLazyIndex == null || firstVisibleLazyIndex <= 0

    /**
     * Whether the user has scrolled within [threshold] items of the
     * top (the oldest loaded entry): the highest visible LazyColumn
     * index is within [threshold] of the last item.
     * [lastVisibleLazyIndex] is the highest index in
     * `layoutInfo.visibleItemsInfo`, or null when nothing is laid
     * out; [totalItemsCount] is `layoutInfo.totalItemsCount`.
     */
    fun isNearTop(
        lastVisibleLazyIndex: Int?,
        totalItemsCount: Int,
        threshold: Int,
    ): Boolean =
        lastVisibleLazyIndex != null &&
            lastVisibleLazyIndex >= totalItemsCount - 1 - threshold

    /**
     * Whether a newly saved entry should pull the note to the bottom
     * (LazyColumn index 0). Notes scroll on a new entry only while
     * the user sits at the bottom — reading older history must not
     * yank the list. Every entry is the user's own, so there is no
     * incoming/outgoing split to make (unlike the thread's
     * `shouldAutoScrollToBottom`, where a sent message always
     * scrolls): [wasAtBottom] is the whole rule.
     *
     * [wasAtBottom] must be the PRE-insertion value: after the new
     * entry lands at index 0 the anchor shifts (old index 0 → 1)
     * and the live at-bottom state already reads false (the thread's
     * round-44 lesson).
     */
    fun shouldAutoScrollToBottom(wasAtBottom: Boolean): Boolean = wasAtBottom
}
