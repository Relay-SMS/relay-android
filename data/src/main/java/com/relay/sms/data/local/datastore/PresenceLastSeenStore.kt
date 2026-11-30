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
 * Round 69 — the persisted last-seen timestamps (Relay-to-Relay
 * presence): per 1:1 conversation, the last activity timestamp
 * the peer's presence packets stamped. The in-memory
 * [com.relay.sms.e2e.PresenceManager] is the source of truth
 * while the app runs; this store is what survives a restart or
 * an install-over (an uninstall wipes the app data directory
 * and cannot be survived by local storage alone — there is no
 * backup/sync for it, by design).
 *
 * Only the timestamp is persisted. The "Active now" set stays
 * in-memory only: activity is a live signal, and a peer whose
 * app died mid-view must never come back as "Active now" after
 * a restart — they reappear as "Last seen …" instead, and their
 * next heartbeat re-marks them active.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStorePresenceLastSeenStore]); this seam exists so the
 * manager's tests can substitute an in-memory fake.
 */
interface PresenceLastSeenStore {
    /** The persisted map: conversation id → last-seen epoch ms. */
    val flow: Flow<Map<Long, Long>>

    /**
     * Round 71 — a throwing one-shot read of the persisted map,
     * for the presence backfill (`presence_snapshot`): unlike
     * [flow] (fail-soft — a read failure serves an empty map),
     * this THROWS on a read failure, so the caller can tell
     * "the phone has no last-seen yet" (empty map — the receiver
     * clears its map, a real state) from "the read failed"
     * (throw — the caller SKIPS the snapshot frame, because
     * sending an empty snapshot would wrongly clear the
     * receiver's map). The default reads the flow's first value;
     * the DataStore implementation overrides it with a direct
     * read, so the flow's fail-soft catch cannot swallow the
     * failure. The live path keeps using [flow].
     */
    suspend fun snapshot(): Map<Long, Long> = flow.first()

    /**
     * Records [seenAtMs] as the last-seen time for [conversationId].
     * Fail-soft by contract: an implementation must never throw
     * (a failed write only loses the cross-restart copy — the
     * in-memory manager keeps the value for this session, and
     * the next receipt retries the write).
     */
    suspend fun record(conversationId: Long, seenAtMs: Long)

    /**
     * Round 71 — replaces the whole persisted map with [entries]:
     * the presence backfill (`presence_snapshot`) — the phone is
     * the source of truth, so a snapshot drops conversations it
     * does not name, and the store must drop them too, or a
     * restart would resurrect them from the persisted copy.
     * Same fail-soft contract as [record]: never throw.
     */
    suspend fun replaceAll(entries: Map<Long, Long>)
}
