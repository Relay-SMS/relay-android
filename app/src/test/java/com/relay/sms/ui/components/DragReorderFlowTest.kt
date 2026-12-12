/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Categories overhaul — the multi-row continuous drag's
 * insertion index (the desktop `dragInsertionIndex` twin):
 * within a row by centre, across rows by nearest band, past
 * the last row lands at the end, and the dragged item's own
 * rect never counts.
 */
class DragReorderFlowTest {

    // Two rows: a b c / d e (each 100x40, 8 gap).
    private val rects = listOf(
        PillRect("a", 0f, 0f, 100f, 40f),
        PillRect("b", 108f, 0f, 208f, 40f),
        PillRect("c", 216f, 0f, 316f, 40f),
        PillRect("d", 0f, 48f, 100f, 88f),
        PillRect("e", 108f, 48f, 208f, 88f),
    )

    @Test
    fun `dragging inside a row inserts by centre`() {
        // Dragging a rightwards past b's centre, before c's.
        assertThat(dragInsertionIndex(rects, "a", x = 200f, y = 20f)).isEqualTo(1)
        // Dragging c to the far left of its row.
        assertThat(dragInsertionIndex(rects, "c", x = 10f, y = 20f)).isEqualTo(0)
    }

    @Test
    fun `dragging across rows is one continuous gesture`() {
        // Dragging a down into the second row, between d and e.
        assertThat(dragInsertionIndex(rects, "a", x = 120f, y = 68f)).isEqualTo(3)
        // Dragging e up into the first row, after b.
        assertThat(dragInsertionIndex(rects, "e", x = 220f, y = 20f)).isEqualTo(2)
    }

    @Test
    fun `dragging past the last row lands at the end`() {
        assertThat(dragInsertionIndex(rects, "a", x = 400f, y = 300f)).isEqualTo(4)
    }

    @Test
    fun `a single item has nowhere to go`() {
        assertThat(
            dragInsertionIndex(listOf(rects.first()), "a", x = 50f, y = 20f),
        ).isEqualTo(0)
    }
}
