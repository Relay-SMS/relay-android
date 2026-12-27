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
 * Multi-select in the thread: which rows can be selected,
 * and how a selected visible bubble expands to the
 * messages an action acts on. Split out of ThreadScreen.kt
 * (the file sits at Detekt's function limit).
 */

/**
 * Whether this row shows a selection circle: hidden rows
 * (a sticker-pack chunk that is not the anchor, a collapsed
 * stack's non-leader members, an expired chunked group, a
 * still-classifying encrypted part) and undecryptable
 * placeholders stay untouched by multi-select.
 */
internal fun isThreadItemSelectable(
    msg: Message,
    stickerPack: StickerPackTransferUi?,
    imageGroup: ImageGroup?,
    imageGroupExpanded: Boolean,
    chunkedGroupProgress: ChunkedGroupProgress?,
    classificationPending: Boolean,
): Boolean {
    val hiddenChunk = stickerPack != null && !stickerPack.isAnchor
    val hiddenStackMember = imageGroup != null && !imageGroupExpanded &&
        msg.id != imageGroup.key
    val expiredChunkedGroup = chunkedGroupProgress != null &&
        !chunkedGroupProgress.complete &&
        chunkedGroupProgress.expired
    val classifyingPart = classificationPending && stickerPack == null &&
        msg.isIncoming && msg.encrypted &&
        msg.attachments.any {
            com.relay.sms.data.mms.RelayMediaFilename
                .isEncryptedPart(it.mimeType, it.fileName)
        }
    return !hiddenChunk && !hiddenStackMember && !msg.decryptFailed &&
        !expiredChunkedGroup && !classifyingPart
}

/**
 * Multi-select expansion: the selected visible bubbles as the
 * messages an action acts on, chronological. A collapsed photo
 * stack expands to its members; a sticker/HD anchor expands to
 * its leader; expanded stack members and ordinary bubbles are
 * themselves. Hidden rows are never selected.
 */
internal fun resolveSelectedMessages(
    selectedIds: Set<Long>,
    messages: List<Message>,
    imageGroups: Map<Long, ImageGroup>,
    expandedImageGroups: Set<Long>,
    stickerPackTransfers: Map<Long, StickerPackTransferUi>,
): List<Message> {
    if (selectedIds.isEmpty()) return emptyList()
    val resolved = mutableListOf<Message>()
    for (msg in messages) {
        val group = imageGroups[msg.id]
        when {
            group != null && group.key !in expandedImageGroups -> {
                if (msg.id == group.key && group.key in selectedIds) {
                    resolved += group.members
                }
            }
            msg.id in selectedIds -> {
                resolved += stickerPackTransfers[msg.id]?.leaderMessage ?: msg
            }
        }
    }
    return resolved.distinctBy { it.id }
}

/**
 * Multi-select delete pairs: (leader message id, transfer ids)
 * per expanded message, the shape the batch delete already
 * takes for a collapsed HD group — ordinary messages carry an
 * empty transfer set.
 */
internal fun resolveSelectedDeletePairs(
    selectedIds: Set<Long>,
    messages: List<Message>,
    imageGroups: Map<Long, ImageGroup>,
    expandedImageGroups: Set<Long>,
    stickerPackTransfers: Map<Long, StickerPackTransferUi>,
): List<Pair<Long, Set<String>>> {
    val pairs = linkedMapOf<Long, MutableSet<String>>()
    fun add(id: Long, transferId: String?) {
        val set = pairs.getOrPut(id) { mutableSetOf() }
        if (transferId != null) set += transferId
    }
    for (msg in messages) {
        val group = imageGroups[msg.id]
        when {
            group != null && group.key !in expandedImageGroups -> {
                if (msg.id == group.key && group.key in selectedIds) {
                    for (member in group.members) {
                        val ui = stickerPackTransfers[member.id]
                            ?.takeIf { it.isAnchor }
                        add(
                            ui?.transfer?.leaderMessageId ?: member.id,
                            ui?.transfer?.transferId,
                        )
                    }
                }
            }
            msg.id in selectedIds -> {
                val ui = stickerPackTransfers[msg.id]?.takeIf { it.isAnchor }
                add(
                    ui?.transfer?.leaderMessageId ?: msg.id,
                    ui?.transfer?.transferId,
                )
            }
        }
    }
    return pairs.map { (id, transferIds) -> id to transferIds.toSet() }
}
