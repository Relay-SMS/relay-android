/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ScheduledMessageEntity
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.ScheduledState
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.scheduler.RecurrenceRule
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import com.relay.sms.domain.sync.ScheduledSyncSink
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Relay Pro — a recurring schedule that sends spawns exactly one
 * next pending occurrence (fresh row, no client key, armed, and
 * broadcast to linked devices as cancelled-old + created-next).
 * A one-time schedule spawns nothing, and after a Pro lapse the
 * pending occurrence still sends but the series ends.
 */
class RecurringScheduleAttemptTest {

    private val dao = mockk<ScheduledMessageDao>(relaxed = true)
    private val envoyer = mockk<EnvoyerMessageUseCase>()
    private val armed = mutableListOf<Pair<Long, Long>>()
    private val scheduler = object : ScheduledMessageScheduler {
        override fun scheduleAt(scheduledMessageId: Long, epochMillis: Long) {
            armed += scheduledMessageId to epochMillis
        }

        override fun cancel(scheduledMessageId: Long) = Unit
    }
    private val created = mutableListOf<Triple<Long, Long, RecurrenceRule?>>()
    private val cancelled = mutableListOf<Long>()
    private val sink = object : ScheduledSyncSink {
        override suspend fun onScheduledCreated(
            messageId: Long,
            conversationId: Long,
            body: String,
            sendAt: Long,
        ) = Unit

        override suspend fun onScheduledCreated(
            messageId: Long,
            conversationId: Long,
            body: String,
            sendAt: Long,
            recurrence: RecurrenceRule?,
        ) {
            created += Triple(messageId, sendAt, recurrence)
        }

        override suspend fun onScheduledCancelled(messageId: Long) {
            cancelled += messageId
        }
    }
    private val attempt = ScheduledSendAttempt(
        dao,
        envoyer,
        scheduler = scheduler,
        scheduledSyncSink = sink,
    )

    private fun entity(recurrence: String?) = ScheduledMessageEntity(
        id = ID,
        conversationId = 7L,
        addressesCsv = "+15550134",
        body = "Rent reminder",
        scheduledAt = DUE,
        state = ScheduledState.PENDING,
        createdAt = 0L,
        clientMessageId = "desktop-key",
        recurrence = recurrence,
    )

    @BeforeEach
    fun setUp() {
        ProEntitlement.publish(Entitlement(pro = true))
        coEvery { dao.claimForSending(ID, any()) } returns 1
        coEvery { dao.upsert(any()) } returns NEXT_ID
        coEvery {
            envoyer.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(SendReport(listOf(42L), emptyList(), emptyList()))
    }

    @AfterEach
    fun tearDown() {
        ProEntitlement.publish(Entitlement.FREE)
    }

    @Test
    fun `recurring send spawns one next occurrence without the client key`() = runTest {
        coEvery { dao.findById(ID) } returns entity("daily")
        val spawned = slot<ScheduledMessageEntity>()
        coEvery { dao.upsert(capture(spawned)) } returns NEXT_ID

        assertThat(attempt(ID, runAttemptCount = 0, now = DUE))
            .isEqualTo(ScheduledSendAttempt.Verdict.SENT)

        coVerify(exactly = 1) { dao.setState(ID, ScheduledState.SENT) }
        val next = spawned.captured
        assertThat(next.id).isEqualTo(0)
        assertThat(next.state).isEqualTo(ScheduledState.PENDING)
        assertThat(next.clientMessageId).isNull()
        assertThat(next.recurrence).isEqualTo("daily")
        assertThat(next.scheduledAt).isGreaterThan(DUE)
        assertThat(armed).containsExactly(NEXT_ID to next.scheduledAt)
        assertThat(cancelled).containsExactly(ID)
        assertThat(created).hasSize(1)
        assertThat(created[0].first).isEqualTo(NEXT_ID)
        assertThat(created[0].third?.wireValue).isEqualTo("daily")
    }

    @Test
    fun `one-time send spawns nothing`() = runTest {
        coEvery { dao.findById(ID) } returns entity(null)

        assertThat(attempt(ID, runAttemptCount = 0, now = DUE))
            .isEqualTo(ScheduledSendAttempt.Verdict.SENT)

        coVerify(exactly = 0) { dao.upsert(any()) }
        assertThat(armed).isEmpty()
        assertThat(created).isEmpty()
        assertThat(cancelled).isEmpty()
    }

    @Test
    fun `after a lapse the pending occurrence sends and the series ends`() = runTest {
        ProEntitlement.publish(Entitlement.FREE)
        coEvery { dao.findById(ID) } returns entity("weekly")

        assertThat(attempt(ID, runAttemptCount = 0, now = DUE))
            .isEqualTo(ScheduledSendAttempt.Verdict.SENT)

        coVerify(exactly = 1) { dao.setState(ID, ScheduledState.SENT) }
        coVerify(exactly = 0) { dao.upsert(any()) }
        assertThat(armed).isEmpty()
    }

    @Test
    fun `the last counted occurrence ends the series and broadcasts removal`() = runTest {
        coEvery { dao.findById(ID) } returns entity("daily;count=1;anchor=$DUE")

        assertThat(attempt(ID, runAttemptCount = 0, now = DUE))
            .isEqualTo(ScheduledSendAttempt.Verdict.SENT)

        coVerify(exactly = 0) { dao.upsert(any()) }
        assertThat(created).isEmpty()
        assertThat(cancelled).containsExactly(ID)
    }

    @Test
    fun `a linked-device series spawns silently with the remaining count`() = runTest {
        coEvery { dao.findById(ID) } returns
            entity("daily;count=3;anchor=$DUE;series=desktop-key")
        val spawned = slot<ScheduledMessageEntity>()
        coEvery { dao.upsert(capture(spawned)) } returns NEXT_ID

        assertThat(attempt(ID, runAttemptCount = 0, now = DUE))
            .isEqualTo(ScheduledSendAttempt.Verdict.SENT)

        assertThat(spawned.captured.clientMessageId).isNull()
        assertThat(spawned.captured.recurrence)
            .isEqualTo("daily;count=2;anchor=$DUE;series=desktop-key")
        // The originator advances its own record: no phone-originated
        // broadcast that would duplicate the entry there.
        assertThat(created).isEmpty()
        assertThat(cancelled).isEmpty()
    }

    private companion object {
        const val ID = 11L
        const val NEXT_ID = 12L
        const val DUE = 1_800_000_000_000L
    }
}
