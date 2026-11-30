/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 70 — the reversed note list's index mapping: the newest entry
 * is LazyColumn index 0 (the bottom), the oldest is the last index,
 * and loading older entries never shifts an existing entry's
 * LazyColumn index (older entries append to the reversed feed).
 */
class NoteListIndexingTest {

    /** The newest entry is index 0, the oldest is last. */
    @Test
    fun `newest maps to zero and oldest to last`() {
        assertThat(NoteListIndexing.lazyIndexForMessage(49, 50)).isEqualTo(0)
        assertThat(NoteListIndexing.lazyIndexForMessage(0, 50)).isEqualTo(49)
        assertThat(NoteListIndexing.lazyIndexForMessage(25, 50)).isEqualTo(24)
    }

    /** The reverse mapping recovers the chronological index. */
    @Test
    fun `chrono index round-trips in both directions`() {
        for (chrono in 0 until 50) {
            val lazy = NoteListIndexing.lazyIndexForMessage(chrono, 50)
            assertThat(NoteListIndexing.chronoIndexForLazy(lazy, 50)).isEqualTo(chrono)
        }
    }

    /** Indices past the end of the list (or negative) are not entries. */
    @Test
    fun `out of range lazy indices return null`() {
        assertThat(NoteListIndexing.chronoIndexForLazy(50, 50)).isNull()
        assertThat(NoteListIndexing.chronoIndexForLazy(-1, 50)).isNull()
    }

    /** An empty window has no entries at any index. */
    @Test
    fun `empty window maps nothing`() {
        assertThat(NoteListIndexing.chronoIndexForLazy(0, 0)).isNull()
    }

    /** A single entry sits at the bottom. */
    @Test
    fun `single entry is at the bottom`() {
        assertThat(NoteListIndexing.lazyIndexForMessage(0, 1)).isEqualTo(0)
        assertThat(NoteListIndexing.chronoIndexForLazy(0, 1)).isEqualTo(0)
    }

    /**
     * Loading older entries prepends chronologically (the window grows
     * and every existing entry's chronological index shifts up by the
     * number loaded) but APPENDS to the reversed feed — so an existing
     * entry keeps its LazyColumn index and the reading position holds
     * with no anchor restore. A 200-entry prepend is the case the old
     * anchor restore existed for.
     */
    @Test
    fun `loading older entries does not shift existing lazy indices`() {
        // Window of 50: the newest is lazy 0, the oldest is lazy 49.
        assertThat(NoteListIndexing.lazyIndexForMessage(49, 50)).isEqualTo(0)
        assertThat(NoteListIndexing.lazyIndexForMessage(0, 50)).isEqualTo(49)
        // 200 older entries load: same entries, now chrono 200..249 in
        // a window of 250 — their lazy indices are unchanged.
        assertThat(NoteListIndexing.lazyIndexForMessage(249, 250)).isEqualTo(0)
        assertThat(NoteListIndexing.lazyIndexForMessage(200, 250)).isEqualTo(49)
        assertThat(NoteListIndexing.lazyIndexForMessage(225, 250)).isEqualTo(24)
    }

    /** At the bottom when the lowest visible index is 0, or nothing is laid out yet. */
    @Test
    fun `isAtBottom reads the lowest visible index`() {
        assertThat(NoteListIndexing.isAtBottom(null)).isTrue()
        assertThat(NoteListIndexing.isAtBottom(0)).isTrue()
        assertThat(NoteListIndexing.isAtBottom(1)).isFalse()
        assertThat(NoteListIndexing.isAtBottom(37)).isFalse()
    }

    /** Near the top when the highest visible index is within threshold of the last item. */
    @Test
    fun `isNearTop reads the highest visible index against the last item`() {
        // 50 items, threshold 5: the last item is index 49, so 44 is the boundary.
        assertThat(NoteListIndexing.isNearTop(44, 50, 5)).isTrue()
        assertThat(NoteListIndexing.isNearTop(49, 50, 5)).isTrue()
        assertThat(NoteListIndexing.isNearTop(43, 50, 5)).isFalse()
        assertThat(NoteListIndexing.isNearTop(0, 50, 5)).isFalse()
        assertThat(NoteListIndexing.isNearTop(null, 50, 5)).isFalse()
    }

    /** A new entry scrolls into view only while the user sits at the bottom. */
    @Test
    fun `new entry auto-scrolls only when at the bottom`() {
        assertThat(NoteListIndexing.shouldAutoScrollToBottom(wasAtBottom = true)).isTrue()
        assertThat(NoteListIndexing.shouldAutoScrollToBottom(wasAtBottom = false)).isFalse()
    }
}
