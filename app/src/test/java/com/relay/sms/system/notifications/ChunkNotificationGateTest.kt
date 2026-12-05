/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.stickers.mediaChunkFileName
import com.relay.sms.data.stickers.singleStickerChunkFileName
import com.relay.sms.data.stickers.stickerPackChunkFileName
import com.relay.sms.e2e.E2eMediaKeyStore
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ChunkNotificationGateTest {

    private val transfer = "0123456789abcdef0123456789abcdef"

    private fun attachment(id: Long, messageId: Long, fileName: String?) = AttachmentEntity(
        id = id,
        messageId = messageId,
        mimeType = "application/octet-stream",
        fileName = fileName,
        sizeBytes = 10,
        localUri = "/tmp/$id",
    )

    private fun gate(
        own: List<AttachmentEntity>,
        conversation: List<AttachmentEntity>,
        keyNames: Map<String, String?> = emptyMap(),
    ): ChunkNotificationGate {
        val dao = mockk<AttachmentDao> {
            coEvery { findForMessage(any()) } returns own
            coEvery { findForConversation(any()) } returns conversation
        }
        val keys = mockk<E2eMediaKeyStore> {
            // Like the real store: only the requested ids come back.
            coEvery { namesFor(any()) } answers {
                keyNames.filterKeys { it in firstArg<List<String>>() }
            }
        }
        return ChunkNotificationGate(dao, keys)
    }

    @Test
    fun `incomplete chunk suppresses, completing chunk notifies with video label`() = runTest {
        val first = attachment(1, 1, mediaChunkFileName(transfer, 1, 3, "mp4"))
        val second = attachment(2, 2, mediaChunkFileName(transfer, 2, 3, "mp4"))
        val third = attachment(3, 3, mediaChunkFileName(transfer, 3, 3, "mp4"))
        assertThat(gate(listOf(first), listOf(first)).decisionForMessage(9, 1))
            .isEqualTo(ChunkNotificationGate.Decision.Suppress)
        assertThat(
            gate(listOf(third), listOf(first, second, third)).decisionForMessage(9, 3),
        ).isEqualTo(ChunkNotificationGate.Decision.Complete("🎞️ Video"))
    }

    @Test
    fun `encrypted part name resolves through its media key`() = runTest {
        val own = attachment(1, 1, "relay-media-aaaaaaaaaaaaaaaa.bin")
        val other = attachment(2, 2, "relay-media-bbbbbbbbbbbbbbbb.bin")
        val names = mapOf(
            "aaaaaaaaaaaaaaaa" to mediaChunkFileName(transfer, 1, 2, "jpg"),
            "bbbbbbbbbbbbbbbb" to mediaChunkFileName(transfer, 2, 2, "jpg"),
        )
        assertThat(gate(listOf(other), listOf(own, other), names).decisionForMessage(9, 2))
            .isEqualTo(ChunkNotificationGate.Decision.Complete("🖼️ Photo"))
        assertThat(gate(listOf(own), listOf(own), names).decisionForMessage(9, 1))
            .isEqualTo(ChunkNotificationGate.Decision.Suppress)
    }

    @Test
    fun `encrypted part with key not yet arrived suppresses`() = runTest {
        // Kristin 2026-12-04: HD chunks landing before their keys
        // each posted a notification. The part name alone must
        // suppress; the key-arrival hook re-decides.
        val pending = attachment(1, 1, "relay-media-aaaaaaaaaaaaaaaa.bin")
        assertThat(gate(listOf(pending), listOf(pending)).decisionForMessage(9, 1))
            .isEqualTo(ChunkNotificationGate.Decision.Suppress)
    }

    @Test
    fun `encrypted part with key known non-chunk notifies as before`() = runTest {
        val part = attachment(1, 1, "relay-media-aaaaaaaaaaaaaaaa.bin")
        val names = mapOf("aaaaaaaaaaaaaaaa" to "photo.jpg")
        assertThat(gate(listOf(part), listOf(part), names).decisionForMessage(9, 1))
            .isEqualTo(ChunkNotificationGate.Decision.NotChunk)
    }

    @Test
    fun `re-sent chunk after completion does not notify again`() = runTest {
        val first = attachment(1, 1, mediaChunkFileName(transfer, 1, 2, "mp4"))
        val second = attachment(2, 2, mediaChunkFileName(transfer, 2, 2, "mp4"))
        val resent = attachment(3, 3, mediaChunkFileName(transfer, 2, 2, "mp4"))
        assertThat(
            gate(listOf(resent), listOf(first, second, resent)).decisionForMessage(9, 3),
        ).isEqualTo(ChunkNotificationGate.Decision.Suppress)
    }

    @Test
    fun `sticker and sticker pack chunks gate the same way`() = runTest {
        val stickerFirst =
            attachment(1, 1, singleStickerChunkFileName(transfer, 1, 2, "webp"))
        val stickerSecond =
            attachment(2, 2, singleStickerChunkFileName(transfer, 2, 2, "webp"))
        assertThat(
            gate(listOf(stickerFirst), listOf(stickerFirst)).decisionForMessage(9, 1),
        ).isEqualTo(ChunkNotificationGate.Decision.Suppress)
        assertThat(
            gate(listOf(stickerSecond), listOf(stickerFirst, stickerSecond))
                .decisionForMessage(9, 2),
        ).isEqualTo(ChunkNotificationGate.Decision.Complete("🏷️ Sticker"))
        val packFirst = attachment(3, 3, stickerPackChunkFileName(transfer, 1, 2))
        val packSecond = attachment(4, 4, stickerPackChunkFileName(transfer, 2, 2))
        assertThat(
            gate(listOf(packFirst), listOf(packFirst)).decisionForMessage(9, 3),
        ).isEqualTo(ChunkNotificationGate.Decision.Suppress)
        assertThat(
            gate(listOf(packSecond), listOf(packFirst, packSecond)).decisionForMessage(9, 4),
        ).isEqualTo(ChunkNotificationGate.Decision.Complete("🏷️ Sticker pack"))
    }

    @Test
    fun `plain media is not a chunk`() = runTest {
        val photo = attachment(1, 1, "photo.jpg")
        assertThat(gate(listOf(photo), listOf(photo)).decisionForMessage(9, 1))
            .isEqualTo(ChunkNotificationGate.Decision.NotChunk)
    }
}
