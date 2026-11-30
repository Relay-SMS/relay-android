/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.usecase.BlockNumberUseCase
import com.relay.sms.domain.usecase.DeleteScheduledMessageUseCase
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.RetrySendUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.domain.usecase.SendReactionUseCase
import com.relay.sms.domain.usecase.UnblockNumberUseCase
import com.relay.sms.sync.SyncMessageSource
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 69 item 12 — the hub glue carries the peer's first-read
 * time (`read_at`) on the synced message: `messagesAfter` (live
 * `message_new`) and `messagesBefore` (snapshot `messages_batch`)
 * both map the stored [com.relay.sms.domain.model.Message.readAt]
 * onto the wire, and an unread message carries none. The stamp
 * itself (first-read only) lives in the DAO query and is covered
 * in [com.relay.sms.data.local.db.MessageReadReceiptTest]; the
 * live push on receipt is covered in
 * [com.relay.sms.sync.SyncEngineTest].
 */
class RepositorySyncMessageSourceReadReceiptTest {

    private val context = mockk<Context>()
    private val repository = mockk<ConversationRepository>()

    private fun source(): SyncMessageSource =
        RepositorySyncMessageSource(
            context = context,
            repository = repository,
            defaultSmsAppChecker = mockk<DefaultSmsAppChecker>(),
            envoyerMessage = mockk<EnvoyerMessageUseCase>(),
            retrySend = mockk<RetrySendUseCase>(),
            sendReaction = mockk<SendReactionUseCase>(),
            settings = mockk<AppSettingsSource>(),
            scheduledMessageRepository = mockk<ScheduledMessageRepository>(),
            scheduleMessageUseCase = mockk<ScheduleMessageUseCase>(),
            deleteScheduledMessage = mockk<DeleteScheduledMessageUseCase>(),
            contactsRepository = mockk<ContactRepository>(),
            blockNumber = mockk<BlockNumberUseCase>(),
            unblockNumber = mockk<UnblockNumberUseCase>(),
        )

    @Test fun `messagesAfter carries read_at when the message was read`() = runTest {
        coEvery { repository.messagesAfter(123L, 789L) } returns listOf(
            message(id = 790L).copy(readAt = 1_700_000_100_000L),
        )

        val result = source().messagesAfter(123L, 789L)

        assertThat(result).hasSize(1)
        assertThat(result[0].readAt).isEqualTo(1_700_000_100_000L)
    }

    @Test fun `messagesAfter omits read_at when the message was never read`() = runTest {
        coEvery { repository.messagesAfter(123L, 789L) } returns listOf(
            message(id = 790L),
        )

        val result = source().messagesAfter(123L, 789L)

        assertThat(result).hasSize(1)
        assertThat(result[0].readAt).isNull()
    }

    @Test fun `messagesBefore carries read_at on the snapshot batch`() = runTest {
        coEvery { repository.messagesBefore(123L, 0L, 200) } returns listOf(
            message(id = 790L).copy(readAt = 1_700_000_100_000L),
            message(id = 789L),
        )

        val result = source().messagesBefore(123L, 0L, 200)

        assertThat(result.map { it.readAt }).containsExactly(
            1_700_000_100_000L,
            null,
        ).inOrder()
    }
}
