/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.domain.model.Message
import com.relay.sms.stickers.StickerPackTransferUi

/**
 * Stable identity for one chunked transfer in the unseen-count
 * calculation. The leader's address is part of the key so two
 * group members sending transfers that happen to share an id
 * (or the same pack in both directions) never merge.
 */
internal fun unseenTransferKey(ui: StickerPackTransferUi): String {
    val transfer = ui.transfer
    return listOf(
        transfer.transferId,
        if (transfer.incoming) "in" else "out",
        transfer.mediaExtension.orEmpty(),
        transfer.singleStickerExtension.orEmpty(),
        ui.leaderMessage.address,
    ).joinToString(":")
}

/** Keys of every transfer that is complete in [transfers]. */
internal fun completedUnseenTransferKeys(
    transfers: Map<Long, StickerPackTransferUi>,
): Set<String> = transfers.values
    .filter { it.transfer.complete }
    .mapTo(mutableSetOf(), ::unseenTransferKey)

/**
 * How many messages arrived below the reader's position since
 * [lastSeenMessageId] — the scroll-down chip's count.
 *
 * Ordinary messages count one each. A chunked transfer (HD
 * photo/video/GIF, a chunked single sticker, or a sticker pack)
 * counts NOTHING while it is still downloading — Kristin saw
 * "20 new messages" for one HD video, one per chunk
 * (2026-12-06) — and exactly one once it completes, however
 * many chunk rows it took. Grouped/multi sends are one count
 * per completed transfer, so a two-photo stack that finishes
 * while the reader is scrolled up reads as two.
 *
 * [seenCompletedTransferKeys] holds the transfers that were
 * already complete the last time the reader sat at the bottom:
 * a duplicate chunk re-sent after that must not recount a
 * finished image. A transfer that was complete at or before
 * the seen boundary is likewise excluded even without the key
 * set (its parts up to the boundary already made a whole).
 *
 * [pendingEncryptedMediaIds] are incoming encrypted-media rows
 * whose key has not landed, so nobody yet knows whether they
 * are a chunk or a whole photo: they count nothing until the
 * key classifies them, then the transfer/ordinary rules above
 * take over.
 */
internal fun unseenMessageCount(
    messages: List<Message>,
    lastSeenMessageId: Long,
    transfers: Map<Long, StickerPackTransferUi>,
    pendingEncryptedMediaIds: Set<Long>,
    seenCompletedTransferKeys: Set<String>,
): Int {
    if (lastSeenMessageId < 0L) return 0
    val seenIndex = messages.indexOfLast { it.id == lastSeenMessageId }
    if (seenIndex < 0) return 0

    // Transfers already whole at the seen boundary: the chunk
    // indices present at or before it (read off the rows, since
    // a duplicate chunk replaces its part's latest copy). Their
    // later duplicate chunks are not new messages.
    val indicesAtBoundary = mutableMapOf<String, MutableSet<Int>>()
    val totalsByKey = mutableMapOf<String, Int>()
    for (index in 0..seenIndex) {
        val ui = transfers[messages[index].id]
        val chunkIndex = ui?.chunkIndex
        if (ui != null && chunkIndex != null) {
            val key = unseenTransferKey(ui)
            totalsByKey[key] = ui.transfer.total
            indicesAtBoundary.getOrPut(key) { mutableSetOf() } += chunkIndex
        }
    }
    val alreadyCompleteKeys = indicesAtBoundary
        .filter { (key, indices) ->
            indices == (1..(totalsByKey[key] ?: 0)).toSet()
        }
        .keys

    var count = 0
    val countedTransferKeys = mutableSetOf<String>()
    for (index in seenIndex + 1 until messages.size) {
        val message = messages[index]
        val ui = transfers[message.id]
        if (ui == null) {
            if (message.id !in pendingEncryptedMediaIds) count++
        } else if (ui.transfer.complete) {
            val key = unseenTransferKey(ui)
            val alreadySeen =
                key in seenCompletedTransferKeys || key in alreadyCompleteKeys
            if (!alreadySeen && countedTransferKeys.add(key)) count++
        }
    }
    return count
}
