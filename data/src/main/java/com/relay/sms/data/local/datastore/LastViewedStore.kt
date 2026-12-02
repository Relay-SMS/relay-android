/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Round 73 — the persisted "last viewed this thread"
 * timestamps (Relay-to-Relay presence, boot-ping fix): per
 * conversation (1:1 or group thread), the last time THIS user
 * viewed that thread. The in-memory thread ViewModel is the
 * source of truth while the app runs; this store is what
 * survives a restart, so the boot answer ([com.relay.sms.e2e
 * .BootStatusResponder]) can report the real last-viewed time
 * instead of the hub stamping the answer's arrival time as
 * last-seen.
 *
 * This is OUR viewing, not a peer's: it must NOT be confused
 * with [PresenceLastSeenStore], the hub's record of PEERS'
 * last activity. The two stores answer opposite questions
 * ("when did I last look?" vs "when was the peer last
 * active?"), so they stay separate files with separate caps.
 * One timestamp per conversation, overwrite-only — the same
 * rule Kristin approved for last-seen: the latest view wins,
 * no history piles up.
 *
 * Only the timestamp is persisted. Whether a thread is open
 * right now stays in-memory only: viewing is a live signal,
 * and a thread left open across a restart must never come
 * back as "viewing" — the next thread-open re-sends VIEWING.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStoreLastViewedStore]); this seam exists so the
 * ViewModel's tests can substitute an in-memory fake.
 */
interface LastViewedStore {
    /** The persisted map: conversation id → last-viewed epoch ms. */
    val flow: Flow<Map<Long, Long>>

    /**
     * A one-shot read of the persisted map, for the boot
     * answer: the default reads the flow's first value. The
     * DataStore implementation overrides it with a direct
     * read, so the flow's fail-soft catch cannot swallow a
     * failure — a failed read must read as "never viewed"
     * (the responder then skips the frame), not as an empty
     * map that would be indistinguishable from it.
     */
    suspend fun snapshot(): Map<Long, Long> = flow.first()

    /**
     * Records [viewedAtMs] as the last-viewed time for
     * [conversationId]. Fail-soft by contract: an
     * implementation must never throw (a failed write only
     * loses the cross-restart copy — the next thread-open
     * retries the write).
     */
    suspend fun record(conversationId: Long, viewedAtMs: Long)
}
