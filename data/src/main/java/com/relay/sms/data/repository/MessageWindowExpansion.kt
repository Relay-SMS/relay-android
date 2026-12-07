/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

/**
 * One message row reduced to what window expansion needs.
 *
 * [logicalKey] identifies the visible unit the row belongs to: a
 * chunked HD/sticker transfer collapses to one key for all its
 * parts, every other message is its own key. [chunkIndex] is the
 * 1-based part index for a recognised chunk, null otherwise.
 * [unknownChunkLike] marks an encrypted media part whose key has
 * not landed yet — it may be any part of a transfer, so a window
 * boundary on it may be cutting that transfer in half.
 */
internal data class WindowRowRef(
    val id: Long,
    val logicalKey: String,
    val chunkIndex: Int? = null,
    val unknownChunkLike: Boolean = false,
)

/**
 * The thread window limit counts VISIBLE messages, but chunked
 * transfers store one row per part — a 64-part HD video alone
 * overflows the 50-row initial window, so the window used to cut
 * the transfer in half: it rendered as still-receiving at the
 * part count that fit, the photos before it never loaded, and
 * every older E2E notice piled up above the cut until the user
 * scrolled and paging widened the window (Kristin 2026-12-06).
 *
 * The repository therefore expands the fetched rows backwards
 * until the window holds [limit] logical units and its oldest
 * row does not cut a transfer, then trims whole logical units
 * from the front. These are the pure decisions; the fetching
 * lives in [ConversationRepositoryImpl.observeMessagesWindow].
 */
internal object MessageWindowExpansion {

    /** Visible units in [rows]: one per transfer, one per other message. */
    fun logicalCount(rows: List<WindowRowRef>): Int =
        rows.map { it.logicalKey }.distinct().size

    /**
     * True when more older rows must be fetched: fewer than
     * [limit] visible units loaded, or the oldest row cuts a
     * transfer (a chunk part past the first, or an encrypted part
     * whose index is not known yet).
     */
    fun needsOlder(rows: List<WindowRowRef>, limit: Int): Boolean {
        if (rows.isEmpty()) return false
        if (logicalCount(rows) < limit) return true
        val oldest = rows.first()
        return oldest.unknownChunkLike || (oldest.chunkIndex ?: 1) > 1
    }

    /**
     * Index of the first row to keep so the suffix holds at most
     * [limit] visible units without cutting a transfer: the cut
     * never lands inside a transfer whose earlier parts would be
     * dropped, so a suffix that starts mid-transfer keeps the
     * whole transfer even when that exceeds [limit] by the
     * transfer's one visible unit.
     */
    fun trimStart(rows: List<WindowRowRef>, limit: Int): Int {
        if (logicalCount(rows) <= limit) return 0
        val firstIndexByKey = HashMap<String, Int>()
        rows.forEachIndexed { index, row -> firstIndexByKey.putIfAbsent(row.logicalKey, index) }
        // Suffix logical counts, so the scan below stays linear
        // even when expansion fetched thousands of chunk rows.
        val suffixCounts = IntArray(rows.size + 1)
        val seenFromRight = HashSet<String>()
        for (index in rows.indices.reversed()) {
            if (seenFromRight.add(rows[index].logicalKey)) {
                suffixCounts[index] = suffixCounts[index + 1] + 1
            } else {
                suffixCounts[index] = suffixCounts[index + 1]
            }
        }
        var start = 0
        while (start < rows.size && suffixCounts[start] > limit) {
            start++
        }
        // Back the cut up to the first part of any transfer it
        // would slice, repeating because backing up can expose
        // another sliced transfer before it.
        var moved = true
        while (moved) {
            moved = false
            for (index in start until rows.size) {
                val first = firstIndexByKey.getValue(rows[index].logicalKey)
                if (first < start) {
                    start = first
                    moved = true
                    break
                }
            }
        }
        return start
    }
}
