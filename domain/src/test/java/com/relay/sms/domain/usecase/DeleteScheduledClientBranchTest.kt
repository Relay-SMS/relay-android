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
 * Round 72 — the delete wire branch: in client mode the schedule
 * lives on the hub, so the wire cancel goes first (a local-only
 * delete would leave a message that still fires); in hub mode the
 * delete broadcasts `scheduled_message_cancelled`, so linked
 * devices drop the schedule live. The sync source's cancels delete
 * through here, so a desktop-initiated cancel by row id reaches
 * the tablet as a broadcast, not just as the ack.
 */
class DeleteScheduledClientBranchTest {

    private class FakeRepo(rows: List<ScheduledMessage>) : ScheduledMessageRepository {
        private val byId = rows.associateBy { it.id }.toMutableMap()
        val deletedWithAttachments = mutableListOf<Long>()

        override fun observePending(): Flow<List<ScheduledMessage>> = flowOf(emptyList())
        override fun observeFailed(): Flow<List<ScheduledMessage>> = flowOf(emptyList())
        override fun observeVisibleCount(): Flow<Int> = flowOf(0)
        override suspend fun allUnsettled(): List<ScheduledMessage> = byId.values.toList()
        override suspend fun schedule(
            conversationId: Long?,
            addresses: List<PhoneAddress>,
            body: String,
            scheduledAt: Long,
            subId: Int?,
            attachments: List<SendMediaMmsUseCase.AttachmentPayload>,
            clientMessageId: String?,
        ): Outcome<Long> = Outcome.Success(1L)

        override suspend fun findByClientMessageId(clientMessageId: String): ScheduledMessage? =
            byId.values.firstOrNull { it.clientMessageId == clientMessageId }

        override suspend fun findById(id: Long): ScheduledMessage? = byId[id]
        override suspend fun cancel(id: Long): Outcome<Boolean> = Outcome.Success(true)
        override suspend fun markSent(id: Long) = Unit
        override suspend fun markFailed(id: Long) = Unit
        override suspend fun rearmPending(id: Long, scheduledAt: Long) = Unit
        override suspend fun delete(id: Long) = Unit
        override suspend fun deleteWithAttachments(id: Long) {
            deletedWithAttachments += id
        }

        override suspend fun clearAttachments(id: Long) = Unit
    }

    private class FakeScheduler : ScheduledMessageScheduler {
        val cancelled = mutableListOf<Long>()
        override fun scheduleAt(scheduledMessageId: Long, epochMillis: Long) = Unit
        override fun cancel(scheduledMessageId: Long) {
            cancelled += scheduledMessageId
        }
    }

    private class FakeSink : ScheduledSyncSink {
        val cancelled = mutableListOf<Long>()

        override suspend fun onScheduledCreated(
            messageId: Long,
            conversationId: Long,
            body: String,
            sendAt: Long,
        ) = Unit

        override suspend fun onScheduledCancelled(messageId: Long) {
            cancelled += messageId
        }
    }

    private fun row(id: Long, key: String?) = ScheduledMessage(
        id = id,
        conversationId = 9L,
        addresses = listOf(PhoneAddress.of("+33600000001")),
        body = "salut",
        scheduledAt = System.currentTimeMillis() + 3_600_000L,
        subId = null,
        state = ScheduledMessage.State.PENDING,
        createdAt = System.currentTimeMillis(),
        clientMessageId = key,
    )

    @Test
    fun `client delete of a mirrored row cancels by row id, then deletes locally`() = runBlocking {
        val repo = FakeRepo(listOf(row(5L, "hub:4242")))
        val scheduler = FakeScheduler()
        val gateway = FakeClientSendGateway(clientMode = true)
        val useCase = DeleteScheduledMessageUseCase(repo, scheduler, gateway)

        val res = useCase(5L)

        assertThat(res).isEqualTo(Outcome.Success(Unit))
        assertThat(gateway.cancelByIdCalls).containsExactly("4242")
        assertThat(gateway.cancelCalls).isEmpty()
        assertThat(scheduler.cancelled).containsExactly(5L)
        assertThat(repo.deletedWithAttachments).containsExactly(5L)
    }

    @Test
    fun `offline client delete of a mirrored row fails and keeps the row`() = runBlocking {
        val repo = FakeRepo(listOf(row(5L, "hub:4242")))
        val gateway = FakeClientSendGateway(clientMode = true, cancelByIdResult = false)
        val useCase = DeleteScheduledMessageUseCase(repo, FakeScheduler(), gateway)

        val res = useCase(5L)

        assertThat(res).isEqualTo(Outcome.Failure(AppError.ClientOffline))
        assertThat(gateway.cancelByIdCalls).containsExactly("4242")
        assertThat(repo.deletedWithAttachments).isEmpty()
    }

    @Test
    fun `client delete of a client-created row cancels by key, then deletes locally`() = runBlocking {
        val repo = FakeRepo(listOf(row(5L, "key-5")))
        val gateway = FakeClientSendGateway(clientMode = true)
        val useCase = DeleteScheduledMessageUseCase(repo, FakeScheduler(), gateway)

        val res = useCase(5L)

        assertThat(res).isEqualTo(Outcome.Success(Unit))
        assertThat(gateway.cancelCalls).containsExactly("key-5")
        assertThat(gateway.cancelByIdCalls).isEmpty()
        assertThat(repo.deletedWithAttachments).containsExactly(5L)
    }

    @Test
    fun `client delete of a keyless row deletes locally only, no frame`() = runBlocking {
        val repo = FakeRepo(listOf(row(5L, null)))
        val gateway = FakeClientSendGateway(clientMode = true)
        val useCase = DeleteScheduledMessageUseCase(repo, FakeScheduler(), gateway)

        val res = useCase(5L)

        assertThat(res).isEqualTo(Outcome.Success(Unit))
        assertThat(gateway.cancelCalls).isEmpty()
        assertThat(gateway.cancelByIdCalls).isEmpty()
        assertThat(repo.deletedWithAttachments).containsExactly(5L)
    }

    @Test
    fun `hub delete broadcasts the cancelled frame`() = runBlocking {
        val repo = FakeRepo(listOf(row(5L, null)))
        val scheduler = FakeScheduler()
        val gateway = FakeClientSendGateway(clientMode = false)
        val sink = FakeSink()
        val useCase = DeleteScheduledMessageUseCase(repo, scheduler, gateway, sink)

        val res = useCase(5L)

        assertThat(res).isEqualTo(Outcome.Success(Unit))
        assertThat(scheduler.cancelled).containsExactly(5L)
        assertThat(repo.deletedWithAttachments).containsExactly(5L)
        assertThat(sink.cancelled).containsExactly(5L)
    }
}
