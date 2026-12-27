/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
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
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.domain.usecase.SendReactionUseCase
import com.relay.sms.domain.usecase.UnblockNumberUseCase
import com.relay.sms.sync.CancelResult
import com.relay.sms.sync.ScheduleResult
import com.relay.sms.sync.SyncMessageSource
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Phase 2 — the glue's scheduled-send behavior, against mocked
 * collaborators. The dedup tests are the load-bearing ones: a missed
 * dedup means a duplicate scheduled message (and a duplicate charged
 * SMS at fire time), so every dedup state is pinned here — unseen,
 * seen-pending (scheduled row), and seen-fired (sent row) — plus the
 * validation guards and the key preservation through the use case.
 */
class RepositorySyncMessageSourceSchedulingTest {

    private val context = mockk<Context>()
    private val repository = mockk<ConversationRepository>()
    private val defaultSmsAppChecker = mockk<DefaultSmsAppChecker>()
    private val envoyer = mockk<EnvoyerMessageUseCase>()
    private val retrySend = mockk<RetrySendUseCase>()
    private val sendReaction = mockk<SendReactionUseCase>()
    private val settings = mockk<AppSettingsSource>()
    private val scheduledMessages = mockk<ScheduledMessageRepository>()
    private val scheduleUseCase = mockk<ScheduleMessageUseCase>()
    private val deleteScheduled = mockk<DeleteScheduledMessageUseCase>()
    private val contactsRepository = mockk<ContactRepository>()
    private val blockNumber = mockk<BlockNumberUseCase>()
    private val unblockNumber = mockk<UnblockNumberUseCase>()

    private val source: SyncMessageSource = RepositorySyncMessageSource(
        context = context,
        repository = repository,
        defaultSmsAppChecker = defaultSmsAppChecker,
        envoyerMessage = envoyer,
        retrySend = retrySend,
        sendReaction = sendReaction,
        settings = settings,
        scheduledMessageRepository = scheduledMessages,
        scheduleMessageUseCase = scheduleUseCase,
        deleteScheduledMessage = deleteScheduled,
        contactsRepository = contactsRepository,
        blockNumber = blockNumber,
        unblockNumber = unblockNumber,
    )

    // -- schedule: unseen ------------------------------------------------

    @Test fun `an unseen key schedules through the phone scheduler with the key`() = runTest {
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { repository.findMessageByClientMessageId(CLIENT_KEY) } returns null
        coEvery {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(4242L)

        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Happy birthday!", SEND_AT)

        assertThat(result).isEqualTo(ScheduleResult.Scheduled(messageId = 4242L, sendAt = SEND_AT))
        coVerify(exactly = 1) {
            scheduleUseCase.invoke(
                123L,
                match { it.map { a -> a.raw } == listOf("+15551234567") },
                "Happy birthday!",
                SEND_AT,
                null,
                emptyList(),
                CLIENT_KEY,
            )
        }
    }

    // -- schedule: dedup ---------------------------------------------------

    @Test fun `a seen pending key returns the stored scheduled row and never schedules twice`() = runTest {
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT)

        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Happy birthday!", SEND_AT)

        assertThat(result).isEqualTo(ScheduleResult.Scheduled(messageId = 4242L, sendAt = SEND_AT))
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a seen pending key returns the stored time even when the retry asks another`() = runTest {
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT)

        // The stored row is authoritative — a retry asking a different
        // time does not move the schedule, it finds the existing one.
        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Happy birthday!", SEND_AT + 60_000L)

        assertThat(result).isEqualTo(ScheduleResult.Scheduled(messageId = 4242L, sendAt = SEND_AT))
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a key whose message already fired returns the sent row and never schedules`() = runTest {
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { repository.findMessageByClientMessageId(CLIENT_KEY) } returns
            message(id = 789L, status = com.relay.sms.domain.model.Message.Status.SENT)

        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Happy birthday!", SEND_AT)

        assertThat(result).isEqualTo(ScheduleResult.Scheduled(messageId = 789L, sendAt = SEND_AT))
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    // -- schedule: guards --------------------------------------------------

    @Test fun `a past send_at is refused without touching the scheduler`() = runTest {
        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Hi", System.currentTimeMillis() - 1_000L)

        assertThat(result).isEqualTo(
            ScheduleResult.Failed(
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The scheduled time must be in the future.",
            ),
        )
        coVerify(exactly = 0) { repository.findById(any()) }
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a blank body is refused without touching the scheduler`() = runTest {
        val result = source.scheduleMessage(CLIENT_KEY, 123L, "   ", SEND_AT)

        assertThat(result).isEqualTo(
            ScheduleResult.Failed(
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The message could not be scheduled.",
            ),
        )
        coVerify(exactly = 0) { repository.findById(any()) }
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a body over the 64 KB cap is refused without touching the scheduler`() = runTest {
        val result = source.scheduleMessage(CLIENT_KEY, 123L, "x".repeat(64 * 1024 + 1), SEND_AT)

        assertThat(result).isEqualTo(
            ScheduleResult.Failed(
                code = SyncProtocol.MessageFailed.MESSAGE_TOO_LONG,
                message = "The message is too long to send.",
            ),
        )
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `an unknown conversation is refused without touching the scheduler`() = runTest {
        coEvery { repository.findById(999L) } returns null

        val result = source.scheduleMessage(CLIENT_KEY, 999L, "Hi", SEND_AT)

        assertThat(result).isEqualTo(
            ScheduleResult.Failed(
                code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                message = "Conversation not found.",
            ),
        )
        coVerify(exactly = 0) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a vault conversation schedules like any other at the source`() = runTest {
        // Vault conversation sync — the engine gates scheduling
        // into a Vault conversation per session declaration.
        coEvery { repository.findById(123L) } returns conversation(inVault = true)
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { repository.findMessageByClientMessageId(CLIENT_KEY) } returns null
        coEvery {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(4242L)

        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Hi", SEND_AT)

        assertThat(result).isEqualTo(
            ScheduleResult.Scheduled(messageId = 4242L, sendAt = SEND_AT),
        )
    }

    @Test fun `a scheduler failure maps to internal`() = runTest {
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { repository.findMessageByClientMessageId(CLIENT_KEY) } returns null
        coEvery {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Failure(AppError.Validation("scheduledAt must be in the future"))

        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Hi", SEND_AT)

        assertThat(result).isEqualTo(
            ScheduleResult.Failed(
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The message could not be scheduled.",
            ),
        )
    }

    // -- cancel ----------------------------------------------------------

    @Test fun `cancel deletes the scheduled row through the phone delete path`() = runTest {
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT)
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
    }

    @Test fun `cancel of an unknown key acks without touching the delete path`() = runTest {
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { scheduledMessages.allUnsettled() } returns emptyList()

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 0) { deleteScheduled.invoke(any()) }
    }

    @Test fun `cancel by key after the first fire deletes the spawned series row`() = runTest {
        // The first occurrence fired and spawned a keyless next
        // row carrying the series key: cancelling by the client
        // key must cancel the whole series, not ack a no-op.
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns null
        coEvery { scheduledMessages.allUnsettled() } returns listOf(
            scheduled(id = 4243L, clientMessageId = null).copy(
                recurrence = com.relay.sms.domain.scheduler.RecurrenceRule(
                    com.relay.sms.domain.scheduler.RecurrenceCadence.DAILY,
                    count = 2,
                    anchorMs = SEND_AT,
                    seriesKey = CLIENT_KEY,
                ),
            ),
        )
        coEvery { deleteScheduled.invoke(4243L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4243L) }
    }

    @Test fun `cancel of an already fired schedule acks and deletes its trace row`() = runTest {
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, state = ScheduledMessage.State.SENT)
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
    }

    @Test fun `cancel then re-schedule with the same key creates a fresh schedule`() = runTest {
        // The row is there for the cancel, gone for the re-schedule —
        // the delete freed the key, no tombstone blocks it.
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT) andThen null
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { repository.findMessageByClientMessageId(CLIENT_KEY) } returns null
        coEvery {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(4243L)

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(CancelResult.Cancelled)
        val result = source.scheduleMessage(CLIENT_KEY, 123L, "Happy birthday!", SEND_AT)

        assertThat(result).isEqualTo(ScheduleResult.Scheduled(messageId = 4243L, sendAt = SEND_AT))
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
        coVerify(exactly = 1) {
            scheduleUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a delete failure maps to internal`() = runTest {
        coEvery { scheduledMessages.findByClientMessageId(CLIENT_KEY) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT)
        coEvery { deleteScheduled.invoke(4242L) } throws IllegalStateException("boom")

        assertThat(source.cancelScheduledMessage(CLIENT_KEY)).isEqualTo(
            CancelResult.Failed(
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The scheduled message could not be cancelled.",
            ),
        )
    }

    // -- cancel by row id (round 71) -------------------------------------

    @Test fun `cancel by id deletes the scheduled row through the phone delete path`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null)
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessageById(4242L)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
    }

    @Test fun `cancel by id of an unknown id acks without touching the delete path`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns null

        assertThat(source.cancelScheduledMessageById(4242L)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 0) { deleteScheduled.invoke(any()) }
    }

    @Test fun `cancel by id of a vault schedule is ignored without the declaration`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null)
        coEvery { repository.findById(123L) } returns conversation(inVault = true)

        assertThat(source.cancelScheduledMessageById(4242L)).isEqualTo(CancelResult.Cancelled)
        assertThat(source.cancelScheduledMessageById(4242L, includeVault = false))
            .isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 0) { deleteScheduled.invoke(any()) }
    }

    @Test fun `cancel by id of a vault schedule deletes for a declaring session`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null)
        coEvery { repository.findById(123L) } returns conversation(inVault = true)
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessageById(4242L, includeVault = true))
            .isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
    }

    @Test fun `cancel by id of an already fired schedule acks and deletes its trace row`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, state = ScheduledMessage.State.SENT)
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { deleteScheduled.invoke(4242L) } returns Outcome.Success(Unit)

        assertThat(source.cancelScheduledMessageById(4242L)).isEqualTo(CancelResult.Cancelled)
        coVerify(exactly = 1) { deleteScheduled.invoke(4242L) }
    }

    @Test fun `a delete failure on cancel by id maps to internal`() = runTest {
        coEvery { scheduledMessages.findById(4242L) } returns
            scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null)
        coEvery { repository.findById(123L) } returns conversation()
        coEvery { deleteScheduled.invoke(4242L) } throws IllegalStateException("boom")

        assertThat(source.cancelScheduledMessageById(4242L)).isEqualTo(
            CancelResult.Failed(
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The scheduled message could not be cancelled.",
            ),
        )
    }

    // -- pending snapshot (round 71) -------------------------------------

    @Test fun `pending lists map phone-created pending rows in flow order`() = runTest {
        every { scheduledMessages.observePending() } returns flowOf(
            listOf(
                scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null),
                scheduled(id = 4243L, scheduledAt = SEND_AT + 60_000L, clientMessageId = null),
            ),
        )

        assertThat(source.pendingScheduledMessages()).containsExactly(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4242",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT,
                state = "pending",
            ),
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4243",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT + 60_000L,
                state = "pending",
            ),
        ).inOrder()
    }

    @Test fun `a desktop-created row is excluded from the pending list`() = runTest {
        every { scheduledMessages.observePending() } returns flowOf(
            listOf(
                scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = CLIENT_KEY),
                scheduled(id = 4243L, scheduledAt = SEND_AT, clientMessageId = null),
            ),
        )

        assertThat(source.pendingScheduledMessages()).containsExactly(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4243",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT,
                state = "pending",
            ),
        )
    }

    @Test fun `a row with no conversation is excluded from the pending list`() = runTest {
        every { scheduledMessages.observePending() } returns flowOf(
            listOf(
                scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null, conversationId = null),
                scheduled(id = 4243L, scheduledAt = SEND_AT, clientMessageId = null),
            ),
        )

        assertThat(source.pendingScheduledMessages()).containsExactly(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4243",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT,
                state = "pending",
            ),
        )
    }

    @Test fun `a settled row is excluded from the pending list`() = runTest {
        every { scheduledMessages.observePending() } returns flowOf(
            listOf(
                scheduled(id = 4242L, scheduledAt = SEND_AT, clientMessageId = null, state = ScheduledMessage.State.SENT),
                scheduled(id = 4243L, scheduledAt = SEND_AT, clientMessageId = null, state = ScheduledMessage.State.FAILED),
                scheduled(id = 4244L, scheduledAt = SEND_AT, clientMessageId = null),
            ),
        )

        assertThat(source.pendingScheduledMessages()).containsExactly(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4244",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT,
                state = "pending",
            ),
        )
    }

    @Test fun `a row with attachments is flagged in the pending list`() = runTest {
        every { scheduledMessages.observePending() } returns flowOf(
            listOf(
                scheduled(
                    id = 4242L,
                    scheduledAt = SEND_AT,
                    clientMessageId = null,
                    attachments = listOf(
                        SendMediaMmsUseCase.AttachmentPayload(File("photo.jpg"), "image/jpeg"),
                    ),
                ),
            ),
        )

        assertThat(source.pendingScheduledMessages()).containsExactly(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4242",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = SEND_AT,
                state = "pending",
                hasAttachments = true,
            ),
        )
    }

    @Test fun `a failed pending read propagates instead of answering an empty list`() = runTest {
        every { scheduledMessages.observePending() } returns flow {
            throw IllegalStateException("store unreadable")
        }

        val result = runCatching { source.pendingScheduledMessages() }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
    }

    private companion object {
        /** Far-future send time (2027) — always ahead of the test clock. */
        private const val SEND_AT = 1_800_000_000_000L
    }
}

private fun scheduled(
    id: Long = 4242L,
    scheduledAt: Long = 1_800_000_000_000L,
    clientMessageId: String? = CLIENT_KEY,
    state: ScheduledMessage.State = ScheduledMessage.State.PENDING,
    conversationId: Long? = 123L,
    attachments: List<SendMediaMmsUseCase.AttachmentPayload> = emptyList(),
) = ScheduledMessage(
    id = id,
    conversationId = conversationId,
    addresses = listOf(PhoneAddress.of("+15551234567")),
    body = "Happy birthday!",
    scheduledAt = scheduledAt,
    subId = null,
    state = state,
    createdAt = 0L,
    attachments = attachments,
    clientMessageId = clientMessageId,
)
