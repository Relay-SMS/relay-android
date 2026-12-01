/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import com.relay.sms.domain.sync.ScheduledSyncSink
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Round 72 — the live `scheduled_message_new` broadcast: a
 * phone-created schedule crosses the sink as soon as it exists,
 * so linked devices learn it without waiting for the next
 * (re)connect. Only phone-created schedules cross: a row carrying
 * a client key is a linked device's own schedule, which it already
 * tracks by that key — and a conversation-less row has nothing to
 * display under.
 */
class ScheduleMessageSinkTest {

    private class FakeSink : ScheduledSyncSink {
        data class Created(
            val messageId: Long,
            val conversationId: Long,
            val body: String,
            val sendAt: Long,
        )

        val created = mutableListOf<Created>()
        val cancelled = mutableListOf<Long>()

        override suspend fun onScheduledCreated(
            messageId: Long,
            conversationId: Long,
            body: String,
            sendAt: Long,
        ) {
            created += Created(messageId, conversationId, body, sendAt)
        }

        override suspend fun onScheduledCancelled(messageId: Long) {
            cancelled += messageId
        }
    }

    private class FakeRepo(var failSchedule: Boolean = false) : ScheduledMessageRepository {
        val rows = mutableMapOf<Long, ScheduledMessage>()
        var nextId = 1L

        override fun observePending(): Flow<List<ScheduledMessage>> = flowOf(emptyList())
        override fun observeFailed(): Flow<List<ScheduledMessage>> = flowOf(emptyList())
        override fun observeVisibleCount(): Flow<Int> = flowOf(0)
        override suspend fun allUnsettled(): List<ScheduledMessage> = rows.values.toList()
        override suspend fun schedule(
            conversationId: Long?,
            addresses: List<PhoneAddress>,
            body: String,
            scheduledAt: Long,
            subId: Int?,
            attachments: List<SendMediaMmsUseCase.AttachmentPayload>,
            clientMessageId: String?,
        ): Outcome<Long> {
            if (failSchedule) return Outcome.Failure(AppError.Validation("boom"))
            val id = nextId++
            rows[id] = ScheduledMessage(
                id = id,
                conversationId = conversationId,
                addresses = addresses,
                body = body,
                scheduledAt = scheduledAt,
                subId = subId,
                state = ScheduledMessage.State.PENDING,
                createdAt = System.currentTimeMillis(),
                attachments = attachments,
                clientMessageId = clientMessageId,
            )
            return Outcome.Success(id)
        }

        override suspend fun findByClientMessageId(clientMessageId: String): ScheduledMessage? =
            rows.values.firstOrNull { it.clientMessageId == clientMessageId }

        override suspend fun findById(id: Long): ScheduledMessage? = rows[id]
        override suspend fun cancel(id: Long): Outcome<Boolean> = Outcome.Success(true)
        override suspend fun markSent(id: Long) = Unit
        override suspend fun markFailed(id: Long) = Unit
        override suspend fun rearmPending(id: Long, scheduledAt: Long) = Unit
        override suspend fun delete(id: Long) = Unit
        override suspend fun deleteWithAttachments(id: Long) = Unit
        override suspend fun clearAttachments(id: Long) = Unit
    }

    private class FakeScheduler : ScheduledMessageScheduler {
        override fun scheduleAt(scheduledMessageId: Long, epochMillis: Long) = Unit
        override fun cancel(scheduledMessageId: Long) = Unit
    }

    private val seul = listOf(PhoneAddress.of("+33600000001"))
    private val future = System.currentTimeMillis() + 3_600_000L

    @Test
    fun `a phone-created schedule broadcasts the new frame`() = runBlocking {
        val repo = FakeRepo()
        val sink = FakeSink()
        val gateway = FakeClientSendGateway(clientMode = false)
        val useCase = ScheduleMessageUseCase(repo, FakeScheduler(), PassthroughAttachmentStore(), gateway, sink)

        val res = useCase(9L, seul, "salut plus tard", future, null)

        assertThat(res).isInstanceOf(Outcome.Success::class.java)
        val rowId = (res as Outcome.Success).value
        assertThat(sink.created).containsExactly(FakeSink.Created(rowId, 9L, "salut plus tard", future))
        assertThat(sink.cancelled).isEmpty()
    }

    @Test
    fun `a schedule with a client key never broadcasts`() = runBlocking {
        val repo = FakeRepo()
        val sink = FakeSink()
        val gateway = FakeClientSendGateway(clientMode = false)
        val useCase = ScheduleMessageUseCase(repo, FakeScheduler(), PassthroughAttachmentStore(), gateway, sink)

        // The desktop-created path (via the sync source): the
        // desktop already tracks this schedule by its key.
        val res = useCase(9L, seul, "salut", future, null, clientMessageId = "sched-key-1")

        assertThat(res).isInstanceOf(Outcome.Success::class.java)
        assertThat(sink.created).isEmpty()
    }

    @Test
    fun `a schedule without a conversation never broadcasts`() = runBlocking {
        val repo = FakeRepo()
        val sink = FakeSink()
        val gateway = FakeClientSendGateway(clientMode = false)
        val useCase = ScheduleMessageUseCase(repo, FakeScheduler(), PassthroughAttachmentStore(), gateway, sink)

        val res = useCase(null, seul, "salut", future, null)

        assertThat(res).isInstanceOf(Outcome.Success::class.java)
        assertThat(sink.created).isEmpty()
    }

    @Test
    fun `a failed schedule never broadcasts`() = runBlocking {
        val repo = FakeRepo(failSchedule = true)
        val sink = FakeSink()
        val gateway = FakeClientSendGateway(clientMode = false)
        val useCase = ScheduleMessageUseCase(repo, FakeScheduler(), PassthroughAttachmentStore(), gateway, sink)

        val res = useCase(9L, seul, "salut", future, null)

        assertThat(res).isInstanceOf(Outcome.Failure::class.java)
        assertThat(sink.created).isEmpty()
    }
}
