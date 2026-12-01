/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.sync.SyncProtocol
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/**
 * Round 72 — the linked tablet's receive-and-apply for
 * `set_chat_background`: one hub frame becomes the stored image
 * file plus the mirror row the thread screen renders from. The
 * DAO is a mock (the row write is asserted, never a real Room),
 * the files land in a temp dir (the store is real). The hub-side
 * twin lives in
 * [com.relay.sms.system.sync.RepositorySyncMessageSource].
 */
class ChatBackgroundApplierTest {

    @TempDir
    lateinit var tempDir: File

    /** Three JPEG-magic bytes plus a payload byte, as standard base64. */
    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00.toByte())
    private val jpegB64 = Base64.getEncoder().encodeToString(jpegBytes)

    private fun applier(dao: ConversationDao): ChatBackgroundApplier {
        val context = mockk<Context>()
        every { context.filesDir } returns tempDir
        return ChatBackgroundApplier(dao, context)
    }

    private fun backgroundFile(localId: Long): File =
        File(File(tempDir, "chat-backgrounds"), "bg_$localId.jpg")

    @Test fun `an image frame stores the file and writes the row`() = runTest {
        val dao = mockk<ConversationDao>(relaxed = true)
        applier(dao).apply(
            11L,
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = jpegB64,
                brightness = 75,
            ),
        )
        assertThat(backgroundFile(11L).readBytes()).isEqualTo(jpegBytes)
        coVerify {
            dao.setBackground(11L, "chat-backgrounds/bg_11.jpg", null, 0.75f)
        }
    }

    @Test fun `a colour frame deletes the stored image and writes the row`() = runTest {
        val dao = mockk<ConversationDao>(relaxed = true)
        backgroundFile(11L).apply {
            parentFile.mkdirs()
            writeBytes(jpegBytes)
        }
        applier(dao).apply(
            11L,
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "color",
                color = "#C2185B",
            ),
        )
        assertThat(backgroundFile(11L).exists()).isFalse()
        coVerify { dao.setBackground(11L, null, 0xFFC2185B.toInt(), null) }
    }

    @Test fun `a clear frame deletes the stored image and writes the row`() = runTest {
        val dao = mockk<ConversationDao>(relaxed = true)
        backgroundFile(11L).apply {
            parentFile.mkdirs()
            writeBytes(jpegBytes)
        }
        applier(dao).apply(
            11L,
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "clear"),
        )
        assertThat(backgroundFile(11L).exists()).isFalse()
        coVerify { dao.setBackground(11L, null, null, null) }
    }

    @Test fun `an invalid frame applies nothing`() = runTest {
        val dao = mockk<ConversationDao>(relaxed = true)
        val applier = applier(dao)
        applier.apply(
            11L,
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "color", color = "red"),
        )
        applier.apply(
            11L,
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "gradient"),
        )
        applier.apply(
            11L,
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = "!!!not-base64!!!",
            ),
        )
        assertThat(backgroundFile(11L).exists()).isFalse()
        coVerify(exactly = 0) { dao.setBackground(any(), any(), any(), any()) }
    }

    @Test fun `an image that will not store leaves the row untouched`() = runTest {
        val dao = mockk<ConversationDao>(relaxed = true)
        // Non-JPEG bytes: the store refuses them, so there is no
        // half-applied background (a row naming a missing file).
        val png = Base64.getEncoder()
            .encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        applier(dao).apply(
            11L,
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "image", imageB64 = png),
        )
        assertThat(backgroundFile(11L).exists()).isFalse()
        coVerify(exactly = 0) { dao.setBackground(any(), any(), any(), any()) }
    }
}
