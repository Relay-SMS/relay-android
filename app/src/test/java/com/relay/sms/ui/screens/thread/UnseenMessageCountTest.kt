/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.stickers.StickerPackTransfer
import com.relay.sms.data.stickers.StickerPackTransferPart
import com.relay.sms.domain.model.Message
import com.relay.sms.stickers.StickerPackTransferUi
import org.junit.jupiter.api.Test

/**
 * The scroll-down chip counts visible messages, not chunk rows:
 * an incomplete HD/sticker-pack transfer adds nothing, and a
 * completed one adds exactly one (Kristin 2026-12-06: one HD
 * video read as "20 new messages", one per chunk).
 */
class UnseenMessageCountTest {

    private fun message(id: Long, outgoing: Boolean = false) = Message(
        id = id,
        conversationId = 1L,
        address = "+15551234567",
        body = "",
        type = Message.Type.MMS,
        direction = if (outgoing) {
            Message.Direction.OUTGOING
        } else {
            Message.Direction.INCOMING
        },
        date = id,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.RECEIVED,
        errorCode = null,
        attachmentsCount = 1,
        subId = null,
        scheduledAt = null,
    )

    /** Transfer UI for every chunk row in [chunkIds] (1-based parts). */
    private fun transferRows(
        transferId: String,
        chunkIds: List<Long>,
        total: Int,
        mediaExtension: String? = "mp4",
        singleStickerExtension: String? = null,
    ): Map<Long, StickerPackTransferUi> {
        val transfer = StickerPackTransfer(
            transferId = transferId,
            incoming = true,
            total = total,
            parts = chunkIds.mapIndexed { index, id ->
                StickerPackTransferPart(
                    index = index + 1,
                    messageId = id,
                    attachmentId = id,
                )
            },
            leaderMessageId = chunkIds.first(),
            lastMessageId = chunkIds.last(),
            anchorMessageId = chunkIds.last(),
            singleStickerExtension = singleStickerExtension,
            mediaExtension = mediaExtension,
        )
        val ui = StickerPackTransferUi(
            transfer = transfer,
            chunkAttachments = emptyList(),
            isAnchor = false,
            leaderMessage = message(chunkIds.first()),
            lastMessage = message(chunkIds.last()),
            showTimestamp = false,
            showStatus = false,
            showSenderAvatar = false,
        )
        return chunkIds.withIndex().associate { (index, id) ->
            id to ui.copy(chunkIndex = index + 1)
        }
    }

    private fun count(
        messages: List<Message>,
        lastSeen: Long,
        transfers: Map<Long, StickerPackTransferUi> = emptyMap(),
        pending: Set<Long> = emptySet(),
        seenCompleted: Set<String> = emptySet(),
    ): Int = unseenMessageCount(
        messages,
        lastSeen,
        transfers,
        pending,
        seenCompleted,
    )

    @Test
    fun `ordinary messages after the seen boundary count one each`() {
        val messages = (1L..4L).map(::message)
        assertThat(count(messages, lastSeen = 2L)).isEqualTo(2)
        assertThat(count(messages, lastSeen = 4L)).isEqualTo(0)
        assertThat(count(messages, lastSeen = -1L)).isEqualTo(0)
        assertThat(count(messages, lastSeen = 99L)).isEqualTo(0)
    }

    @Test
    fun `an incomplete HD transfer adds nothing, however many chunks`() {
        val chunkIds = (2L..21L).toList()
        val messages = listOf(message(1L)) + chunkIds.map(::message)
        val transfers = transferRows("hd", chunkIds, total = 64)
        assertThat(count(messages, lastSeen = 1L, transfers)).isEqualTo(0)
    }

    @Test
    fun `a completed HD transfer counts exactly one`() {
        val chunkIds = (2L..21L).toList()
        val messages = listOf(message(1L)) + chunkIds.map(::message)
        val transfers = transferRows("hd", chunkIds, total = chunkIds.size)
        assertThat(count(messages, lastSeen = 1L, transfers)).isEqualTo(1)
    }

    @Test
    fun `grouped transfers count one per completed member`() {
        val first = listOf(2L, 3L)
        val second = listOf(4L, 5L)
        val third = listOf(6L)
        val messages = listOf(message(1L)) +
            (first + second + third).map(::message)
        val transfers = transferRows("a", first, total = 2, mediaExtension = "jpg") +
            transferRows("b", second, total = 2, mediaExtension = "jpg") +
            transferRows("c", third, total = 4, mediaExtension = "jpg")
        assertThat(count(messages, lastSeen = 1L, transfers)).isEqualTo(2)
    }

    @Test
    fun `a completed sticker pack counts one, an incomplete one nothing`() {
        val chunkIds = listOf(2L, 3L, 4L)
        val messages = listOf(message(1L)) + chunkIds.map(::message)
        val complete = transferRows(
            "pack",
            chunkIds,
            total = 3,
            mediaExtension = null,
        )
        val incomplete = transferRows(
            "pack",
            chunkIds,
            total = 9,
            mediaExtension = null,
        )
        assertThat(count(messages, lastSeen = 1L, complete)).isEqualTo(1)
        assertThat(count(messages, lastSeen = 1L, incomplete)).isEqualTo(0)
    }

    @Test
    fun `completion after the reader saw part of the transfer counts one`() {
        val chunkIds = listOf(2L, 3L, 4L)
        val messages = listOf(message(1L)) + chunkIds.map(::message)
        val transfers = transferRows("hd", chunkIds, total = 3)
        // The reader sat at the bottom with chunks 2-3 in, then
        // scrolled up; chunk 4 completed the video below them.
        assertThat(count(messages, lastSeen = 3L, transfers)).isEqualTo(1)
    }

    @Test
    fun `a duplicate chunk after a seen completion does not recount`() {
        val chunkIds = listOf(2L, 3L)
        val duplicate = message(4L)
        val messages = listOf(message(1L)) + chunkIds.map(::message) + duplicate
        val transfers = transferRows("hd", chunkIds, total = 2) +
            transferRows("hd", chunkIds, total = 2).getValue(3L)
                .let { ui -> mapOf(4L to ui) }
        assertThat(count(messages, lastSeen = 3L, transfers)).isEqualTo(0)
        // Same, via the seen-at-the-bottom key set alone.
        val seenKeys = completedUnseenTransferKeys(transfers)
        assertThat(
            count(messages, lastSeen = 1L, transfers, seenCompleted = seenKeys),
        ).isEqualTo(0)
    }

    @Test
    fun `pending encrypted media counts nothing until classified`() {
        val messages = listOf(message(1L), message(2L), message(3L))
        assertThat(
            count(messages, lastSeen = 1L, pending = setOf(2L)),
        ).isEqualTo(1)
    }
}
