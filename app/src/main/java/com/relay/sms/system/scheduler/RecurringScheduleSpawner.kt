/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import com.relay.sms.core.result.runCatchingCancellable
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ScheduledMessageEntity
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.ScheduledState
import com.relay.sms.domain.scheduler.RecurrenceRule
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import com.relay.sms.domain.sync.NoOpScheduledSyncSink
import com.relay.sms.domain.sync.ScheduledSyncSink
import timber.log.Timber
import java.time.ZoneId

/**
 * Relay Pro — after a recurring schedule sends, spawn its next
 * occurrence as a fresh PENDING row and arm it.
 *
 * The fired row settles SENT like any one-time schedule; the
 * series lives on in exactly one pending row at a time, so
 * cancelling that row cancels the series. The spawned row
 * carries NO client key even when the series began on a linked
 * device: the key is an idempotency key for one send, and
 * reusing it would collide with the message the fired
 * occurrence already produced. The series key inside the stored
 * rule remembers the origin instead: a phone-created series'
 * next occurrence crosses on `scheduled_message_new` / the
 * `scheduled_messages` snapshot (and the fired row's removal on
 * `scheduled_message_cancelled`), while a linked-device series
 * stays with its originator's own record — it advances that
 * record locally, and cancelling by its client key finds the
 * spawned row by series key and cancels the whole series.
 * The spawned row's rule carries the remaining count; when the
 * count or the until bound ends the series, nothing spawns and
 * the fired row's removal still broadcasts, so linked devices
 * drop the entry.
 *
 * Pro lapse: the pending occurrence the user already created
 * still sends (existing data stays accessible), but no further
 * occurrence spawns while Pro is inactive — the series ends
 * after that send instead of pausing silently. A spawn failure
 * likewise ends the series: the message already sent, and
 * ending beats any risk of a duplicate send.
 */
internal object RecurringScheduleSpawner {

    /** Spawns + arms + broadcasts the next occurrence of [fired], when it recurs. */
    suspend fun spawnNext(
        fired: ScheduledMessageEntity,
        now: Long,
        dao: ScheduledMessageDao,
        scheduler: ScheduledMessageScheduler,
        sink: ScheduledSyncSink,
    ) {
        val rule = RecurrenceRule.parse(
            fired.recurrence,
            fallbackAnchorDay = java.time.Instant.ofEpochMilli(fired.scheduledAt)
                .atZone(ZoneId.systemDefault()).dayOfMonth,
        ) ?: return
        val phoneCreated = rule.seriesKey == null
        if (!ProEntitlement.isPro) {
            Timber.i(
                "RecurringScheduleSpawner: series %d ends — Pro inactive",
                fired.id,
            )
            if (phoneCreated) sink.onScheduledCancelled(fired.id)
            return
        }
        val next = rule.nextOccurrence(fired.scheduledAt, now, ZoneId.systemDefault())
        if (next == null) {
            Timber.i("RecurringScheduleSpawner: series %d ended", fired.id)
            if (phoneCreated) sink.onScheduledCancelled(fired.id)
            return
        }
        runCatchingCancellable {
            val (nextAt, nextRule) = next
            val nextId = dao.upsert(
                fired.copy(
                    id = 0,
                    scheduledAt = nextAt,
                    state = ScheduledState.PENDING,
                    workId = null,
                    createdAt = now,
                    claimedAt = null,
                    clientMessageId = null,
                    recurrence = nextRule.wireValue,
                ),
            )
            scheduler.scheduleAt(nextId, nextAt)
            if (phoneCreated) {
                // Linked devices drop the fired pending row and
                // learn the next occurrence under its new id,
                // with the remaining count.
                sink.onScheduledCancelled(fired.id)
                val conversationId = fired.conversationId
                if (conversationId != null) {
                    sink.onScheduledCreated(
                        nextId,
                        conversationId,
                        fired.body,
                        nextAt,
                        nextRule,
                    )
                }
            }
            Timber.i(
                "RecurringScheduleSpawner: %d -> next %d at %d (%s)",
                fired.id,
                nextId,
                nextAt,
                nextRule.wireValue,
            )
        }.onFailure {
            Timber.w(it, "RecurringScheduleSpawner: spawn after %d failed", fired.id)
        }
    }
}

/** The no-op scheduler default for tests that never arm work. */
internal object NoOpScheduledMessageScheduler : ScheduledMessageScheduler {
    override fun scheduleAt(scheduledMessageId: Long, epochMillis: Long) = Unit
    override fun cancel(scheduledMessageId: Long) = Unit
}

/** Re-exported default so the attempt's constructor reads plainly. */
internal val DefaultScheduledSyncSink: ScheduledSyncSink = NoOpScheduledSyncSink
