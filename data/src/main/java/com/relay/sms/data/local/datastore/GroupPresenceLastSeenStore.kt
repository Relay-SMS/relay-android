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
 * The persisted per-member group last-seen timestamps
 * (Relay-to-Relay presence): per (group conversation, member),
 * the last activity timestamp that member's group presence
 * packets stamped. The group half of [PresenceLastSeenStore],
 * which is keyed by conversation id alone and cannot hold a
 * per-member timestamp — before this store, group last-seen
 * was in-memory only and a restart dropped it until the
 * member's next VIEWING or STOP.
 *
 * The in-memory [com.relay.sms.e2e.PresenceManager] is the
 * source of truth while the app runs; this store is what
 * survives a restart or an install-over (an uninstall wipes
 * the app data directory and cannot be survived by local
 * storage alone — there is no backup/sync for it, by design).
 * One timestamp per (conversation, member), overwrite-only:
 * the latest signal wins, no history piles up.
 *
 * Only the timestamp is persisted. The group "Active now" set
 * stays in-memory only: activity is a live signal, and a
 * member whose app died mid-view must never come back as
 * "Active now" after a restart — they reappear as "Last seen
 * …" instead, and their next heartbeat re-marks them active.
 *
 * Keys are the conversation id and the member's CANONICAL
 * address (see [com.relay.sms.core.ext.canonicalPhone]): the
 * data-SMS origin address arrives in whatever form the
 * carrier reports, and the same member must map to one key.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStoreGroupPresenceLastSeenStore]); this seam exists
 * so the manager's tests can substitute an in-memory fake.
 */
interface GroupPresenceLastSeenStore {
    /** The persisted map: (conversation id, canonical member) → last-seen epoch ms. */
    val flow: Flow<Map<Pair<Long, String>, Long>>

    /**
     * A throwing one-shot read of the persisted map, for the
     * presence backfill (`presence_snapshot`): unlike [flow]
     * (fail-soft — a read failure serves an empty map), this
     * THROWS on a read failure, so the caller can tell "the
     * phone has no group last-seen yet" (empty map — the
     * receiver clears its map, a real state) from "the read
     * failed" (throw — the caller SKIPS the snapshot frame,
     * because sending an empty snapshot would wrongly clear
     * the receiver's map). The mirror of
     * [PresenceLastSeenStore.snapshot]. The live path keeps
     * using [flow].
     */
    suspend fun snapshot(): Map<Pair<Long, String>, Long> = flow.first()

    /**
     * Records [seenAtMs] as the last-seen time for
     * [memberAddress] in [conversationId] (the address is
     * canonicalised by the implementation). Fail-soft by
     * contract: an implementation must never throw (a failed
     * write only loses the cross-restart copy — the in-memory
     * manager keeps the value for this session, and the next
     * receipt retries the write).
     */
    suspend fun record(conversationId: Long, memberAddress: String, seenAtMs: Long)

    /**
     * Replaces the whole persisted map with [entries]: the
     * presence backfill (`presence_snapshot`) on a linked
     * device — the phone is the source of truth, so a snapshot
     * drops members it does not name, and the store must drop
     * them too, or a restart would resurrect them from the
     * persisted copy. Same fail-soft contract as [record]:
     * never throw.
     */
    suspend fun replaceAll(entries: Map<Pair<Long, String>, Long>)
}
