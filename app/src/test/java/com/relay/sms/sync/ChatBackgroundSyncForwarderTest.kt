/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.ClientAction
import com.relay.sms.domain.clientmode.ClientActionGateway
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.sync.ChatBackgroundSyncSink
import com.relay.sms.domain.sync.PreviousChatBackground
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/**
 * Round 72 — the hub's live chat-background forwarder: a
 * background pick becomes one `set_chat_background` frame, in
 * the direction the device sits on. The mirror of
 * [ScheduledSyncForwarderTest], with the client-mode branch:
 * the hub broadcasts, a linked device sends the frame to the
 * hub with a revert. The server is a mock, the repository is a
 * mock, the gateway is a recording fake — the store is real, so
 * the image bytes on the wire are the bytes on disk.
 */
class ChatBackgroundSyncForwarderTest {

    @TempDir
    lateinit var tempDir: File

    /** Three JPEG-magic bytes plus a payload byte, as standard base64. */
    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00.toByte())
    private val jpegB64 = Base64.getEncoder().encodeToString(jpegBytes)

    /** The recording [ClientActionGateway]: the send result is configurable, a failed send runs the revert. */
    private class FakeGateway(
        var clientMode: Boolean = false,
        var sendResult: Boolean = true,
    ) : ClientActionGateway {
        val sent = mutableListOf<ClientAction>()
        override suspend fun isClientMode(): Boolean = clientMode
        override suspend fun sendAction(
            action: ClientAction,
            revert: (suspend () -> Unit)?,
        ): Boolean {
            sent += action
            if (!sendResult) revert?.invoke()
            return sendResult
        }
        override suspend fun createConversation(
            addresses: List<String>,
            customName: String?,
        ): Outcome<Long> = Outcome.Failure(AppError.Validation("unused"))
        override suspend fun createNote(title: String): Outcome<Long> =
            Outcome.Failure(AppError.Validation("unused"))
        override suspend fun deleteNote(localNoteId: Long): Outcome<Unit> =
            Outcome.Failure(AppError.Validation("unused"))
        override suspend fun deleteNoteMessage(localNoteId: Long, localMessageId: Long): Outcome<Unit> =
            Outcome.Failure(AppError.Validation("unused"))
    }

    private fun conversation(
        imagePath: String? = null,
        colorArgb: Int? = null,
        brightness: Float? = null,
    ): Conversation {
        val conv = mockk<Conversation>()
        every { conv.id } returns 123L
        every { conv.backgroundImagePath } returns imagePath
        every { conv.backgroundColorArgb } returns colorArgb
        every { conv.backgroundBrightness } returns brightness
        return conv
    }

    /** The forwarder plus its server mock, so the tests can verify the broadcast. */
    private fun forwarder(
        repo: ConversationRepository,
        gateway: FakeGateway,
    ): Pair<SyncServer, ChatBackgroundSyncSink> {
        val server = mockk<SyncServer>(relaxed = true)
        val context = mockk<Context>()
        every { context.filesDir } returns tempDir
        return server to ChatBackgroundSyncForwarder(dagger.Lazy { server }, repo, gateway, context)
    }

    private fun storeImage(conversationId: Long) {
        val dir = File(tempDir, "chat-backgrounds").apply { mkdirs() }
        File(dir, "bg_$conversationId.jpg").writeBytes(jpegBytes)
    }

    @Test fun `a hub image pick broadcasts the image with its brightness`() = runTest {
        storeImage(123L)
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation(
            imagePath = "chat-backgrounds/bg_123.jpg",
            brightness = 0.75f,
        )
        val gateway = FakeGateway(clientMode = false)
        val (server, forwarder) = forwarder(repo, gateway)

        forwarder.onBackgroundChanged(123L, null)

        coVerify {
            server.broadcastChatBackground(
                match {
                    it.conversationId == "123" &&
                        it.kind == "image" &&
                        it.imageB64 == jpegB64 &&
                        it.brightness == 75
                },
            )
        }
        assertThat(gateway.sent).isEmpty()
    }

    @Test fun `a hub colour pick broadcasts the colour`() = runTest {
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation(colorArgb = 0xFFC2185B.toInt())
        val gateway = FakeGateway(clientMode = false)
        val (server, forwarder) = forwarder(repo, gateway)

        forwarder.onBackgroundChanged(123L, null)

        coVerify {
            server.broadcastChatBackground(
                match { it.kind == "color" && it.color == "#C2185B" },
            )
        }
    }

    @Test fun `a hub clear broadcasts a clear`() = runTest {
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation()
        val gateway = FakeGateway(clientMode = false)
        val (server, forwarder) = forwarder(repo, gateway)

        forwarder.onBackgroundChanged(123L, null)

        coVerify {
            server.broadcastChatBackground(match { it.kind == "clear" })
        }
    }

    @Test fun `a hub pick whose image file is gone broadcasts nothing`() = runTest {
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation(
            imagePath = "chat-backgrounds/bg_123.jpg",
        )
        val gateway = FakeGateway(clientMode = false)
        val (server, forwarder) = forwarder(repo, gateway)

        forwarder.onBackgroundChanged(123L, null)

        coVerify(exactly = 0) { server.broadcastChatBackground(any()) }
    }

    @Test fun `a tablet pick sends the frame to the hub`() = runTest {
        storeImage(123L)
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation(
            imagePath = "chat-backgrounds/bg_123.jpg",
            brightness = 0.5f,
        )
        val gateway = FakeGateway(clientMode = true)
        val (server, forwarder) = forwarder(repo, gateway)

        forwarder.onBackgroundChanged(123L, PreviousChatBackground(null, null, null))

        assertThat(gateway.sent).containsExactly(
            ClientAction.SetChatBackground(
                localConversationId = 123L,
                kind = "image",
                color = null,
                imageBase64 = jpegB64,
                brightness = 50,
            ),
        )
        coVerify(exactly = 0) { server.broadcastChatBackground(any()) }
    }

    @Test fun `a failed tablet send reverts to the previous background`() = runTest {
        storeImage(123L)
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation(
            imagePath = "chat-backgrounds/bg_123.jpg",
            brightness = 0.5f,
        )
        val gateway = FakeGateway(clientMode = true, sendResult = false)
        val (_, forwarder) = forwarder(repo, gateway)
        val previous = PreviousChatBackground("chat-backgrounds/bg_123.jpg", null, 0.25f)

        forwarder.onBackgroundChanged(123L, previous)

        coVerify { repo.setBackground(123L, "chat-backgrounds/bg_123.jpg", null, 0.25f) }
    }

    @Test fun `a throwing server never throws back into the caller`() = runTest {
        val repo = mockk<ConversationRepository>(relaxed = true)
        coEvery { repo.findById(123L) } returns conversation()
        val gateway = FakeGateway(clientMode = false)
        val (server, forwarder) = forwarder(repo, gateway)
        coEvery { server.broadcastChatBackground(any()) } throws RuntimeException("boom")

        // No assertion on the call itself: the test fails if it throws.
        forwarder.onBackgroundChanged(123L, null)
    }
}
