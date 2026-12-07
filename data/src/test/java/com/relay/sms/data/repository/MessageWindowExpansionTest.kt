/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The thread window counts visible units, not chunk rows: a
 * 64-part HD video must not overflow the 50-row initial window
 * and render as still-receiving until the user scrolls
 * (Kristin 2026-12-06).
 */
class MessageWindowExpansionTest {

    private fun text(id: Long) = WindowRowRef(id = id, logicalKey = "m:$id")

    private fun chunk(id: Long, transfer: String, index: Int) =
        WindowRowRef(id = id, logicalKey = "t:$transfer", chunkIndex = index)

    @Test
    fun `a transfer counts as one visible unit`() {
        val rows = (1..64).map { chunk(it.toLong(), "video", it) } + text(100)

        assertThat(MessageWindowExpansion.logicalCount(rows)).isEqualTo(2)
    }

    @Test
    fun `window cut mid-transfer needs older rows`() {
        // The initial 50 rows of a 64-part video: parts 15..64.
        val rows = (15..64).map { chunk(it.toLong(), "video", it) }

        assertThat(MessageWindowExpansion.needsOlder(rows, limit = 50)).isTrue()
    }

    @Test
    fun `window starting at a transfer leader with enough units is settled`() {
        val rows = (1..64).map { chunk(it.toLong(), "video", it) } +
            (100..148).map { text(it.toLong()) }

        assertThat(MessageWindowExpansion.needsOlder(rows, limit = 50)).isFalse()
    }

    @Test
    fun `unknown encrypted part at the boundary needs older rows`() {
        val rows = listOf(
            WindowRowRef(id = 1, logicalKey = "m:1", unknownChunkLike = true),
        ) + (2..50).map { text(it.toLong()) }

        assertThat(MessageWindowExpansion.needsOlder(rows, limit = 50)).isTrue()
    }

    @Test
    fun `trim drops whole units and never slices a transfer`() {
        // Two photos (32 parts each) then a video (64 parts),
        // limit 2: the video plus one photo, whole.
        val rows = (1..32).map { chunk(it.toLong(), "photo-a", it) } +
            (33..64).map { chunk(it.toLong(), "photo-b", it - 32) } +
            (65..128).map { chunk(it.toLong(), "video", it - 64) }

        val start = MessageWindowExpansion.trimStart(rows, limit = 2)

        assertThat(rows[start].logicalKey).isEqualTo("t:photo-b")
        assertThat(rows[start].chunkIndex).isEqualTo(1)
    }

    @Test
    fun `trim backs up over interleaved transfer parts`() {
        // Transfer parts interleaved with texts: cutting to the
        // last unit would slice the transfer, so it stays whole.
        val rows = listOf(
            chunk(1, "video", 1),
            text(2),
            chunk(3, "video", 2),
            text(4),
        )

        val start = MessageWindowExpansion.trimStart(rows, limit = 2)

        assertThat(start).isEqualTo(0)
    }
}
