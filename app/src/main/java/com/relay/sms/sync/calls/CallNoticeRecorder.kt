/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.calls

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.e2e.E2eNoticeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hub-side call-history recorder: collects the telephony
 * [CallEvent]s, and when a call finishes records one notice pill
 * (missed / incoming / outgoing) in that person's 1:1 thread via
 * [E2eNoticeStore] — the same table as the encryption pills, so
 * the full-set `e2e_notices` sync carries call pills to tablet
 * and desktop with no new frame. The peer is never sent anything.
 *
 * Started once from `MainApplication` in hub mode (the observer is
 * refcounted, so the sync server starting/stopping never kills
 * recording). A call with no existing 1:1 conversation records
 * nothing — Relay does not invent a thread for a caller the user
 * has never messaged. Dedupe is the subject key (ring/dial start):
 * a replayed transition set cannot double-record.
 */
@Singleton
class CallNoticeRecorder @Inject constructor(
    private val observer: CallStateObserver,
    private val tracker: CallNoticeTracker,
    private val notices: E2eNoticeStore,
    private val conversationDao: ConversationDao,
    private val phoneIdentity: PhoneIdentity,
) {
    private var started = false

    @Synchronized
    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        scope.launch {
            observer.events.collect { event ->
                runCatching { onEvent(event) }
                    .onFailure { Timber.w(it, "CallNoticeRecorder: record failed") }
            }
        }
        runCatching { observer.start() }
    }

    private suspend fun onEvent(event: CallEvent) {
        val call = tracker.onEvent(event) ?: return
        val conversationId = conversationIdForAddress(call.number) ?: return
        val existing = notices.noticesForConversation(conversationId)
        if (existing.any { it.kind == call.kind && it.subject == call.subject }) return
        notices.record(conversationId, call.kind, call.startMs, call.subject)
    }

    /** Exact CSV match, then identity fallback (representation drift). */
    private suspend fun conversationIdForAddress(address: String): Long? {
        conversationDao.findByAddressesCsv(address)?.let { return it.id }
        val ident = phoneIdentity.snapshot()
        return conversationDao.snapshotOneToOneConversations().firstOrNull { conv ->
            val raw = PhoneAddress.list(conv.addressesCsv).firstOrNull()?.raw
            raw != null && ident.matches(raw, address)
        }?.id
    }
}
