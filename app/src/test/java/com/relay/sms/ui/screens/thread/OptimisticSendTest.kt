/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work is
 * copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-09 — the instant bubble retires exactly when
 * its real row lands: a newer outgoing row carrying the send's
 * attachment name (plain / sticker) or transfer-id token
 * (chunked). Older rows, incoming rows and other names never
 * retire it early.
 */
class OptimisticSendTest {

    private fun message(
        id: Long,
        incoming: Boolean = false,
        fileName: String? = null,
    ): Message = Message(
        id = id,
        conversationId = 1L,
        address = "peer",
        body = "",
        type = Message.Type.MMS,
        direction = if (incoming) {
            Message.Direction.INCOMING
        } else {
            Message.Direction.OUTGOING
        },
        date = 1_000L,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.PENDING,
        errorCode = null,
        attachmentsCount = if (fileName == null) 0 else 1,
        subId = null,
        scheduledAt = null,
        attachments = listOfNotNull(
            fileName?.let {
                Attachment(
                    id = id,
                    messageId = id,
                    mimeType = "image/jpeg",
                    fileName = it,
                    sizeBytes = 10L,
                    localUri = "file:///tmp/$it",
                    width = null,
                    height = null,
                    durationMs = null,
                )
            },
        ),
    )

    private fun plainSend() = OptimisticSend(
        id = 1L,
        mimeType = "image/jpeg",
        matchNames = setOf("photo.jpg"),
        baselineMaxMessageId = 10L,
    )

    @Test
    fun `plain send lands on its newer outgoing row`() {
        assertThat(
            optimisticSendLanded(plainSend(), listOf(message(11L, fileName = "photo.jpg"))),
        ).isTrue()
    }

    @Test
    fun `older row with the same name does not retire the tile`() {
        assertThat(
            optimisticSendLanded(plainSend(), listOf(message(10L, fileName = "photo.jpg"))),
        ).isFalse()
    }

    @Test
    fun `incoming or differently named rows do not retire the tile`() {
        val messages = listOf(
            message(11L, incoming = true, fileName = "photo.jpg"),
            message(12L, fileName = "other.jpg"),
            message(13L),
        )
        assertThat(optimisticSendLanded(plainSend(), messages)).isFalse()
    }

    @Test
    fun `chunked send lands on its first chunk row by transfer token`() {
        val send = OptimisticSend(
            id = 2L,
            mimeType = "video/mp4",
            matchNames = setOf("abc123"),
            matchByToken = true,
            baselineMaxMessageId = 10L,
        )
        val chunkRow = message(
            11L,
            fileName = "relay-media-abc123-1-of-9.mp4.part",
        )
        assertThat(optimisticSendLanded(send, listOf(chunkRow))).isTrue()
    }

    @Test
    fun `unnamed send never lands by matching`() {
        val send = OptimisticSend(id = 3L, mimeType = "image/png", isSticker = true)
        assertThat(
            optimisticSendLanded(send, listOf(message(99L, fileName = "sticker-x.webp"))),
        ).isFalse()
    }

    @Test
    fun `prune keeps only sends whose row has not landed`() {
        val landed = plainSend()
        val waiting = OptimisticSend(
            id = 4L,
            mimeType = "image/png",
            isSticker = true,
            matchNames = setOf("sticker-y.webp"),
            baselineMaxMessageId = 10L,
        )
        val pruned = pruneLandedOptimisticSends(
            listOf(landed, waiting),
            listOf(message(11L, fileName = "photo.jpg")),
        )
        assertThat(pruned).containsExactly(waiting)
    }
}
