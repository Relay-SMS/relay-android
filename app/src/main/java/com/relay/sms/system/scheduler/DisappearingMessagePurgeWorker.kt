/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.sync.MessageMutationSyncForwarder
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber

/**
 * Disappearing messages — the expiry sweep. One run deletes
 * every message whose `expires_at` has passed (through the
 * repository, so the erase is the manual-delete path: system
 * copy, attachment files, chunk expansion, pin, preview, quote
 * scrub), forwards a linked-device tombstone per erased row so
 * a tablet/desktop drops it too, then re-arms itself for the
 * next stored expiry via [DisappearingMessagePurgeManager].
 *
 * The tombstone needs each row's conversation, which the erase
 * destroys — so the expired refs are captured BEFORE the sweep
 * and matched against the erased ids. Chunk siblings the
 * expansion adds beyond the expired leaders have no captured
 * ref and get no tombstone of their own; the leader's tombstone
 * is the one a linked device renders from.
 *
 * WorkManager delays are not exact (Doze can defer a one-shot),
 * so a 30-second timer deletes at 30 seconds only while the
 * device lets the job run. The backstops bound the lateness:
 * app startup and the 12-hour [TelephonySyncWorker] both
 * enqueue a sweep, and every sweep re-arms the next expiry.
 */
@HiltWorker
class DisappearingMessagePurgeWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val repository: ConversationRepository,
    private val messageDao: MessageDao,
    private val forwarder: MessageMutationSyncForwarder,
    private val manager: DisappearingMessagePurgeManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val now = System.currentTimeMillis()
            // Capture every expired ref first (see class KDoc),
            // paging so a long-off device's whole backlog is
            // tombstoned, not just its first page.
            val refs = runCatching {
                val captured = mutableListOf<com.relay.sms.data.local.db.dao.MessageRef>()
                var offset = 0
                var more = true
                while (more) {
                    val page = messageDao.findExpiredDisappearingRefs(
                        now,
                        REF_CAPTURE_PAGE_SIZE,
                        offset,
                    )
                    captured += page
                    offset += page.size
                    more = page.size == REF_CAPTURE_PAGE_SIZE
                }
                captured
            }.getOrDefault(emptyList())
            val erased = repository.deleteExpiredDisappearingMessages(now)
            if (erased.isNotEmpty()) {
                val conversationById = refs.associate { it.id to it.conversationId }
                val tombstones = erased.mapNotNull { id ->
                    conversationById[id]?.let { conversationId -> id to conversationId }
                }
                if (tombstones.isNotEmpty()) {
                    forwarder.onMessagesDeleted(tombstones)
                }
                Timber.i(
                    "Disappearing purge: %d message(s) erased, %d tombstone(s) forwarded",
                    erased.size,
                    tombstones.size,
                )
            }
            manager.refreshSchedule()
            Result.success()
        } catch (t: Throwable) {
            Timber.w(t, "DisappearingMessagePurgeWorker failed")
            Result.retry()
        }
    }

    companion object {
        private const val REF_CAPTURE_PAGE_SIZE: Int = 500
    }
}
