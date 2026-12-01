/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.sync.ChatBackgroundSyncSink
import com.relay.sms.domain.sync.NoOpChatBackgroundSyncSink
import com.relay.sms.domain.sync.PreviousChatBackground
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Round 72 — [ToggleConversationStateUseCase.setBackground] writes
 * the row and then notifies the sync sink with the background it
 * replaced, so the forwarder can broadcast the pick (or send it to
 * the hub with a revert) — best-effort, so a throwing sink never
 * fails the local write. The sink itself is tested on the app side
 * ([ChatBackgroundSyncForwarderTest]); here only the use-case
 * half is pinned: write first, sink second, previous captured
 * before the write.
 */
class ToggleConversationSetBackgroundTest {

    /** Recording [ChatBackgroundSyncSink]: the notifications, in order. */
    private class RecordingSink(
        var throwOnNotify: Boolean = false,
    ) : ChatBackgroundSyncSink {
        val notifications = mutableListOf<Pair<Long, PreviousChatBackground?>>()

        override suspend fun onBackgroundChanged(
            conversationId: Long,
            previous: PreviousChatBackground?,
        ) {
            notifications += conversationId to previous
            if (throwOnNotify) error("sync down")
        }
    }

    private fun conversation(
        id: Long = 7L,
        imagePath: String? = "chat-backgrounds/bg_7.jpg",
        colorArgb: Int? = null,
        brightness: Float? = 0.5f,
    ) = Conversation(
        id = id,
        threadId = null,
        addresses = listOf(PhoneAddress.of("+14845551234")),
        displayName = null,
        lastMessageAt = 0L,
        lastMessagePreview = null,
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
        backgroundImagePath = imagePath,
        backgroundColorArgb = colorArgb,
        backgroundBrightness = brightness,
    )

    private fun useCase(
        repo: FakeConversationRepository,
        sink: ChatBackgroundSyncSink = NoOpChatBackgroundSyncSink,
    ) = ToggleConversationStateUseCase(
        repo,
        FakeVaultMover(),
        FakeBlockedNumberRepository(),
        FakeClientActionGateway(clientMode = false),
        backgroundSink = sink,
    )

    @Test fun `setBackground writes the row and notifies the sink with the previous background`() {
        runBlocking {
            val repo = FakeConversationRepository(
                conversationsById = mapOf(7L to conversation()),
            )
            val sink = RecordingSink()

            useCase(repo, sink).setBackground(7L, null, 0xFFC2185B.toInt(), null)

            assertThat(repo.backgroundWrites).containsExactly(
                FakeConversationRepository.BackgroundWrite(
                    id = 7L,
                    imagePath = null,
                    colorArgb = 0xFFC2185B.toInt(),
                    brightness = null,
                ),
            )
            assertThat(sink.notifications).containsExactly(
                7L to PreviousChatBackground(
                    imagePath = "chat-backgrounds/bg_7.jpg",
                    colorArgb = null,
                    brightness = 0.5f,
                ),
            )
        }
    }

    @Test fun `setBackground with no previous row still notifies with a null previous`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val sink = RecordingSink()

            useCase(repo, sink).setBackground(7L, "chat-backgrounds/bg_7.jpg", null, 0.75f)

            assertThat(repo.backgroundWrites).hasSize(1)
            assertThat(sink.notifications).containsExactly(7L to null)
        }
    }

    @Test fun `a throwing sink never fails the local write`() {
        runBlocking {
            val repo = FakeConversationRepository(
                conversationsById = mapOf(7L to conversation()),
            )
            val sink = RecordingSink(throwOnNotify = true)

            // The test fails if this throws.
            useCase(repo, sink).setBackground(7L, null, null, null)

            assertThat(repo.backgroundWrites).hasSize(1)
            assertThat(sink.notifications).hasSize(1)
        }
    }
}
