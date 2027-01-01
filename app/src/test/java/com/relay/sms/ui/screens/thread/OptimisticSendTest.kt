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
import com.relay.sms.stickers.HD_MEDIA_TILE_HEIGHT_DP
import com.relay.sms.stickers.HD_MEDIA_TILE_WIDTH_DP
import com.relay.sms.stickers.mediaTileCacheKey
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Kristin 2026-12-09 — the instant bubble retires exactly when
 * its real row lands: a newer outgoing row carrying the send's
 * attachment name (plain / sticker) or transfer-id token
 * (chunked). Older rows, incoming rows and other names never
 * retire it early.
 */
class OptimisticSendTest {

    @Test
    fun `sticker tile reserves the exact final row geometry`() {
        // Kristin 2026-12-10: tap-send sticker dropped/flashed
        // when the Sending pill below it swapped to the real
        // row. Plain: 240dp square alone, status pill overlaid
        // bottom-end 8dp in like the timestamp/lock pill.
        // Chunked: 180dp square plus the timestamp row below
        // (4dp gap, one meta line, no pill padding).
        assertThat(PLAIN_STICKER_TILE_DP).isEqualTo(240)
        assertThat(CHUNKED_STICKER_TILE_DP).isEqualTo(180)
        assertThat(STICKER_STATUS_OVERLAY_INSET_DP).isEqualTo(8)
        assertThat(CHUNKED_STICKER_STATUS_TOP_DP).isEqualTo(4)
    }

    @Test
    fun `processing tile reserves the exact final HD card box`() {
        // Kristin 2026-12-10: Processing (300dp) -> Sending
        // (325dp + MB pill + close X) grew and flashed. One
        // shared 240x325 box through both states; the pill and
        // cancel are overlays inside it.
        assertThat(HD_MEDIA_TILE_WIDTH_DP).isEqualTo(240)
        assertThat(HD_MEDIA_TILE_HEIGHT_DP).isEqualTo(325)
    }

    @Test
    fun `stream tile retires in the emission its real row lands`() {
        // Kristin 2027-01-01: the streamed video's mirror row
        // landed on ack while the tile cleared in a separate
        // update — both showed, list jumped, bubble slid down.
        val older = message(10L, fileName = "old.mp4", mimeType = "video/mp4")
        val landed = message(11L, fileName = "new.mp4", mimeType = "video/mp4")
        assertThat(
            compressingTileLanded(10L, isVideo = true, listOf(older)),
        ).isFalse()
        assertThat(
            compressingTileLanded(10L, isVideo = true, listOf(older, landed)),
        ).isTrue()
        // An incoming video or a photo never retires a video tile.
        assertThat(
            compressingTileLanded(
                10L,
                isVideo = true,
                listOf(message(11L, incoming = true, fileName = "x.mp4", mimeType = "video/mp4")),
            ),
        ).isFalse()
        assertThat(
            compressingTileLanded(
                10L,
                isVideo = true,
                listOf(message(11L, fileName = "x.jpg", mimeType = "image/jpeg")),
            ),
        ).isFalse()
    }

    private fun message(
        id: Long,
        incoming: Boolean = false,
        fileName: String? = null,
        encrypted: Boolean = false,
        mimeType: String = "image/jpeg",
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
        encrypted = encrypted,
        attachments = listOfNotNull(
            fileName?.let {
                Attachment(
                    id = id,
                    messageId = id,
                    mimeType = mimeType,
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

    @Test
    fun `encrypted wire-name row lands the tile in the same emission`() {
        // Kristin 2026-12-10 — the encrypted row's attachment
        // carries a wire name, not the sticker's display name;
        // without this match the tile retired in a separate
        // update and the thread flashed to its pre-send position.
        val send = OptimisticSend(
            id = 5L,
            mimeType = "image/png",
            isSticker = true,
            matchNames = setOf("thumbs-up.webp"),
            baselineMaxMessageId = 10L,
        )
        val row = message(
            11L,
            fileName = "relay-media-9f2c.bin",
            encrypted = true,
            mimeType = "image/webp",
        )
        assertThat(optimisticSendLanded(send, listOf(row))).isTrue()
    }

    @Test
    fun `encrypted incoming or other-family rows do not land the tile`() {
        val send = OptimisticSend(
            id = 6L,
            mimeType = "image/png",
            isSticker = true,
            matchNames = setOf("thumbs-up.webp"),
            baselineMaxMessageId = 10L,
        )
        val messages = listOf(
            message(
                11L,
                incoming = true,
                fileName = "relay-media-9f2c.bin",
                encrypted = true,
                mimeType = "image/webp",
            ),
            message(
                12L,
                fileName = "relay-media-77ab.bin",
                encrypted = true,
                mimeType = "video/mp4",
            ),
            message(
                9L,
                fileName = "relay-media-11cd.bin",
                encrypted = true,
                mimeType = "image/webp",
            ),
        )
        assertThat(optimisticSendLanded(send, messages)).isFalse()
    }

    @Test
    fun `one landed row retires only the oldest of two tiles`() {
        val first = OptimisticSend(
            id = 7L,
            mimeType = "image/png",
            isSticker = true,
            matchNames = setOf("a.webp"),
            baselineMaxMessageId = 10L,
        )
        val second = first.copy(id = 8L, matchNames = setOf("b.webp"))
        val row = message(
            11L,
            fileName = "relay-media-9f2c.bin",
            encrypted = true,
            mimeType = "image/webp",
        )
        val pruned = pruneLandedOptimisticSends(listOf(first, second), listOf(row))
        assertThat(pruned).containsExactly(second)
    }

    @Test
    fun `landed row pairs with its tile id for the list anchor`() {
        // Kristin 2026-12-22 — the real row must inherit the
        // tile's LazyColumn item key at the swap, or removing
        // the anchor item flashes the pre-send position.
        val pairs = landedOptimisticKeyPairs(
            listOf(plainSend()),
            listOf(message(11L, fileName = "photo.jpg")),
        )
        assertThat(pairs).containsExactly(11L, 1L)
    }

    @Test
    fun `media tile cache key survives the promotion rename`() {
        // Promotion renames staged -> durable in the send tap;
        // length+mtime are preserved by rename, path is not.
        // Chip, Processing tile and real bubble must read the
        // one cache entry the chip decoded.
        assertThat(mediaTileCacheKey(123_456L, 1_700_000_000_000L))
            .isEqualTo(mediaTileCacheKey(123_456L, 1_700_000_000_000L))
        assertThat(mediaTileCacheKey(123_456L, 1_700_000_000_000L))
            .isNotEqualTo(mediaTileCacheKey(123_457L, 1_700_000_000_000L))
        assertThat(mediaTileCacheKey(123_456L, 1_700_000_000_000L))
            .isNotEqualTo(mediaTileCacheKey(123_456L, 1_700_000_000_001L))
    }

    @Test
    fun `preview cache key captured in the tap survives promotion rename`() {
        // Kristin 2026-12-23 (7485018d): the tile computed its
        // key in composition, after promotion had renamed the
        // staged file away — length/mtime read 0:0, the chip's
        // decode missed, solid grey Processing tile. The key
        // captured before dispatch must still name the chip
        // entry after the rename.
        val staged = File.createTempFile("staged", ".jpg")
        try {
            staged.writeBytes(ByteArray(940_000) { 7 })
            val captured = optimisticPreviewCacheKey(staged)
            val durable = File(staged.parentFile, "durable-${staged.name}")
            assertThat(staged.renameTo(durable)).isTrue()
            try {
                assertThat(captured).isNotNull()
                assertThat(captured).isNotEqualTo("relay-media-tile:0:0")
                assertThat(captured).isEqualTo(mediaTileCacheKey(durable))
                // The old composition-time read, for the record:
                assertThat(optimisticPreviewCacheKey(staged)).isNull()
            } finally {
                durable.delete()
            }
        } finally {
            staged.delete()
        }
        assertThat(optimisticPreviewCacheKey(null)).isNull()
    }

    @Test
    fun `sending loader hides once the peer has read the media`() {
        // Kristin 2026-12-23: partner received and read the
        // image ("Read 11:16") while the Sending loader stayed
        // over it — the MMS sent-callback never landed, so the
        // row still said PENDING. A read receipt is terminal.
        val pending = message(11L, fileName = "photo.jpg")
        assertThat(
            mediaSendingProgressVisible(pending, pending.attachments),
        ).isTrue()
        val read = pending.copy(readAt = 2_000L)
        assertThat(
            mediaSendingProgressVisible(read, read.attachments),
        ).isFalse()
        val sent = pending.copy(status = Message.Status.SENT)
        assertThat(
            mediaSendingProgressVisible(sent, sent.attachments),
        ).isFalse()
    }
}
