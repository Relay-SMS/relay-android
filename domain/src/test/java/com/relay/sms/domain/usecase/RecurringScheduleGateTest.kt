/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceRule
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * Relay Pro — recurring scheduled messages are gated at the one
 * creation path every entry point rides ([ScheduleMessageUseCase]):
 * free users keep one-time scheduling and are refused a repeat;
 * Pro users schedule the series, hub and client branch alike.
 */
class RecurringScheduleGateTest {

    private class FakeRepo : ScheduledMessageRepository {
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
        ): Outcome<Long> = schedule(
            conversationId,
            addresses,
            body,
            scheduledAt,
            subId,
            attachments,
            clientMessageId,
            recurrence = null,
        )

        override suspend fun schedule(
            conversationId: Long?,
            addresses: List<PhoneAddress>,
            body: String,
            scheduledAt: Long,
            subId: Int?,
            attachments: List<SendMediaMmsUseCase.AttachmentPayload>,
            clientMessageId: String?,
            recurrence: RecurrenceRule?,
        ): Outcome<Long> {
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
                clientMessageId = clientMessageId,
                recurrence = recurrence,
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
        override suspend fun delete(id: Long) {
            rows.remove(id)
        }

        override suspend fun deleteWithAttachments(id: Long) = Unit
        override suspend fun clearAttachments(id: Long) = Unit
    }

    private class FakeScheduler : ScheduledMessageScheduler {
        val armed = mutableListOf<Pair<Long, Long>>()
        override fun scheduleAt(scheduledMessageId: Long, epochMillis: Long) {
            armed += scheduledMessageId to epochMillis
        }

        override fun cancel(scheduledMessageId: Long) = Unit
    }

    private val recipients = listOf(PhoneAddress.of("+15550134"))
    private val future = System.currentTimeMillis() + 3_600_000L
    private val daily = RecurrenceRule(RecurrenceCadence.DAILY)

    @AfterEach
    fun tearDown() {
        ProEntitlement.publish(Entitlement.FREE)
    }

    @Test
    fun `free user cannot create a recurring schedule`() = runBlocking {
        ProEntitlement.publish(Entitlement.FREE)
        val repo = FakeRepo()
        val useCase = ScheduleMessageUseCase(
            repo,
            FakeScheduler(),
            PassthroughAttachmentStore(),
        )
        val result = useCase(9L, recipients, "rent", future, null, recurrence = daily)
        assertThat(result).isInstanceOf(Outcome.Failure::class.java)
        assertThat(repo.rows).isEmpty()
    }

    @Test
    fun `free user keeps one-time scheduling`() = runBlocking {
        ProEntitlement.publish(Entitlement.FREE)
        val repo = FakeRepo()
        val useCase = ScheduleMessageUseCase(
            repo,
            FakeScheduler(),
            PassthroughAttachmentStore(),
        )
        val result = useCase(9L, recipients, "rent", future, null)
        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(repo.rows.values.single().recurrence).isNull()
    }

    @Test
    fun `pro user schedules a series on the hub`() = runBlocking {
        ProEntitlement.publish(Entitlement(pro = true))
        val repo = FakeRepo()
        val scheduler = FakeScheduler()
        val useCase = ScheduleMessageUseCase(repo, scheduler, PassthroughAttachmentStore())
        val result = useCase(9L, recipients, "rent", future, null, recurrence = daily)
        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(repo.rows.values.single().recurrence).isEqualTo(daily)
        assertThat(scheduler.armed).hasSize(1)
    }

    @Test
    fun `pro client branch carries the recurrence to the hub`() = runBlocking {
        ProEntitlement.publish(Entitlement(pro = true))
        val repo = FakeRepo()
        val gateway = FakeClientSendGateway(clientMode = true)
        val useCase = ScheduleMessageUseCase(
            repo,
            FakeScheduler(),
            PassthroughAttachmentStore(),
            gateway,
        )
        val result = useCase(9L, recipients, "rent", future, null, recurrence = daily)
        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(gateway.scheduleCalls.single().recurrence).isEqualTo(daily)
        assertThat(repo.rows.values.single().recurrence).isEqualTo(daily)
    }
}
