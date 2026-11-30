/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import com.relay.sms.di.ApplicationScope
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 67 — last active / presence (Relay-to-Relay, data SMS):
 * the receive-side store. Per conversation, the last activity
 * timestamp and whether the peer is viewing the thread right
 * now, fed by the handshake handler's presence branch
 * ([E2eHandshakeHandler]) and read by the thread header (the
 * "Active now" / "Last seen …" subtitle).
 *
 * The two halves have different lifetimes, on purpose:
 * - The "active" set expires: every VIEWING arms a job that
 *   clears the id [PresencePolicy.ACTIVE_WINDOW_MS] later unless
 *   a newer heartbeat re-armed it first, so a lost STOP — or a
 *   peer whose app died mid-view — can never leave a stuck
 *   "Active now" behind.
 * - The last-seen timestamp NEVER expires: when the active set
 *   drops the id, the header falls back to "Last seen X ago"
 *   from the timestamp, and a STOP updates the timestamp (the
 *   peer was viewing until the moment they left) while clearing
 *   the active set at once.
 *
 * Round 69 — the last-seen timestamp is PERSISTED
 * ([PresenceLastSeenStore]): a restart or an install-over
 * keeps the "Last seen …" subtitle instead of falling back to
 * the phone number until the peer's next VIEWING. The "Active
 * now" set stays in-memory only: activity is a live signal,
 * and a peer whose app died mid-view must never come back as
 * "Active now" after a restart — they reappear as "Last seen
 * …", and their next heartbeat (every 20 s while they view)
 * re-marks them active. An uninstall still wipes the
 * timestamps (the app data directory goes with it); there is
 * no backup/sync for them, by design.
 *
 * The toggle gates the display here: when presence is OFF,
 * incoming packets are dropped before they reach the store, so
 * the header simply shows the number — and a peer still viewing
 * when the user turns the toggle back ON reappears at their next
 * heartbeat (at most 20 s later).
 *
 * Round 71 — the backfill ([applySnapshot]): a linked device
 * runs this same store, fed by the hub's `presence_snapshot`
 * frame on (re)connect instead of by data SMS. The snapshot
 * replaces the last-seen map wholesale (the hub is the source
 * of truth) and re-derives the active set from it, so a tablet
 * that missed the fire-and-forget heartbeats still shows the
 * same "Active now" / "Last seen …" as the phone.
 *
 * 1:1 only for v1: the store is keyed by conversation id, and a
 * group has no single peer — a group presence packet has no
 * defined frame yet (see [PresencePacket]), so nothing feeds a
 * group id here.
 */
@Singleton
class PresenceManager @Inject constructor(
    private val settings: AppSettingsSource,
    @ApplicationScope private val appScope: CoroutineScope,
    // Round 69 — the persisted last-seen timestamps. Nullable
    // with a null default so the existing hand-constructed
    // managers in tests keep compiling (they pass no store and
    // stay in-memory only); Hilt always provides the real store
    // in production. Only this parameter has a default — the
    // other two do not — so no second parameterless @Inject
    // constructor is generated (the round-67 Hilt trap).
    private val lastSeenStore: PresenceLastSeenStore? = null,
) {
    private val lock = Any()

    init {
        // Round 69 — hydrate the last-seen map from the store
        // once, at startup: the timestamps survived the restart
        // (or install-over) and the header can show "Last seen
        // …" before the peer's next VIEWING. In-memory wins on
        // conflict: a presence that landed between construction
        // and this load is newer than anything persisted, so the
        // merge keeps it. The active set is NOT hydrated — it
        // stays in-memory only, by design (see the class KDoc).
        lastSeenStore?.let { store ->
            appScope.launch {
                runCatching { store.flow.first() }.onSuccess { persisted ->
                    if (persisted.isNotEmpty()) {
                        synchronized(lock) {
                            _lastSeenMs.value = persisted + _lastSeenMs.value
                        }
                    }
                }
            }
        }
    }

    /**
     * The last activity timestamp per conversation: the last
     * VIEWING (or STOP) received from that peer. Never cleared
     * by expiry — the header reads "Last seen …" from it.
     */
    private val _lastSeenMs = MutableStateFlow<Map<Long, Long>>(emptyMap())
    val lastSeenMs: StateFlow<Map<Long, Long>> = _lastSeenMs.asStateFlow()

    /** The conversations whose peer is viewing the thread right now. */
    private val _activeConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val activeConversationIds: StateFlow<Set<Long>> = _activeConversationIds.asStateFlow()

    /** The active-expiry job per conversation. Guarded by [lock]. */
    private val expiryJobs = mutableMapOf<Long, Job>()

    /**
     * Records a presence packet for [conversationId]: VIEWING
     * stamps the activity time and marks the peer active (and
     * re-arms its expiry), STOP stamps the activity time too —
     * the peer was viewing until now — and clears the active
     * mark at once. A no-op when the toggle is off. Suspends
     * only to read the toggle from the store
     * ([AppSettingsSource.hydratedOrNull] — a receiver can wake
     * on a cold process, where `state.value` would still hold
     * the defaults); the read is free when the process is
     * already hydrated.
     */
    suspend fun onPresenceReceived(
        conversationId: Long,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!presenceIndicatorsEnabled()) return
        if (viewing) {
            synchronized(lock) {
                _lastSeenMs.value = _lastSeenMs.value + (conversationId to nowMs)
                _activeConversationIds.value = _activeConversationIds.value + conversationId
            }
            armExpiry(conversationId, nowMs)
        } else {
            synchronized(lock) {
                expiryJobs.remove(conversationId)?.cancel()
                _lastSeenMs.value = _lastSeenMs.value + (conversationId to nowMs)
                _activeConversationIds.value = _activeConversationIds.value - conversationId
            }
        }
        // Round 69 — persist the timestamp so it survives a
        // restart or an install-over. Best-effort: the store is
        // fail-soft internally, and the in-memory value is
        // already set above, so a failed write only loses the
        // cross-restart copy (the next receipt retries it).
        lastSeenStore?.record(conversationId, nowMs)
    }

    /**
     * Round 71 — the presence backfill (`presence_snapshot`):
     * replaces the last-seen map WHOLESALE with [entries] (local
     * conversation ids → the phone's last activity times, used
     * verbatim — never re-stamped with the receipt time). The
     * phone is the source of truth: a conversation the snapshot
     * does not name drops out of the map, and an empty snapshot
     * clears it.
     *
     * The active set is re-derived from the new map, not left
     * alone: an entry inside [PresencePolicy.ACTIVE_WINDOW_MS]
     * of [nowMs] counts as viewing right now (its expiry is
     * re-armed for a full window, like a fresh heartbeat — the
     * timestamps are the phone's clock, so a skewed tablet clock
     * can stretch "Active now" by at most one window, and the
     * job still clears it), everything else drops out of the
     * active set at once. Re-deriving is what keeps a stale
     * active mark from outliving the timestamp it came from: a
     * live receipt that predates the snapshot can never leave
     * "Active now" stuck past its own expiry job.
     *
     * Persisted wholesale too ([PresenceLastSeenStore.replaceAll]):
     * the per-entry record would leave dropped conversations in
     * the store, and the next restart would resurrect them. A
     * no-op when the toggle is off, like [onPresenceReceived].
     */
    suspend fun applySnapshot(
        entries: Map<Long, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!presenceIndicatorsEnabled()) return
        val activeIds = entries
            .filter { (_, seenAtMs) -> PresencePolicy.isActive(seenAtMs, nowMs) }
            .keys
        synchronized(lock) {
            expiryJobs.values.forEach { it.cancel() }
            expiryJobs.clear()
            _lastSeenMs.value = entries
            _activeConversationIds.value = activeIds
        }
        for (conversationId in activeIds) {
            armExpiry(conversationId, entries.getValue(conversationId))
        }
        lastSeenStore?.replaceAll(entries)
    }

    /** For tests: whether [conversationId]'s peer is viewing right now. */
    fun isActive(conversationId: Long): Boolean =
        _activeConversationIds.value.contains(conversationId)

    /** For tests: the last activity timestamp for [conversationId], or null. */
    fun lastSeenMsFor(conversationId: Long): Long? = _lastSeenMs.value[conversationId]

    private suspend fun presenceIndicatorsEnabled(): Boolean =
        (settings.hydratedOrNull() ?: AppSettings()).encryption.presenceIndicators

    private fun armExpiry(conversationId: Long, seenAtMs: Long) {
        // The remove, the launch and the put are one atomic step
        // under the lock: a STOP landing between the remove and
        // the put would otherwise leave this job in the map with
        // nothing to cancel it (its body would no-op on the
        // missing timestamp, but the stale entry would linger).
        // The launch itself never runs the body synchronously (it
        // suspends at the delay first), so holding the lock across
        // it cannot deadlock.
        synchronized(lock) {
            expiryJobs.remove(conversationId)?.cancel()
            expiryJobs[conversationId] = appScope.launch {
                delay(PresencePolicy.ACTIVE_WINDOW_MS)
                // Clear only if nothing newer arrived while we slept:
                // the check and the removal are one atomic step under
                // the lock, so a heartbeat landing between them cannot
                // be cleared by this (now stale) job — the newer
                // heartbeat's own job owns the clear from then on.
                // The timestamp is NOT cleared here: expiry only ends
                // "Active now" — "Last seen …" keeps reading it.
                synchronized(lock) {
                    expiryJobs.remove(conversationId)
                    if (_lastSeenMs.value[conversationId] == seenAtMs) {
                        _activeConversationIds.value =
                            _activeConversationIds.value - conversationId
                    }
                }
            }
        }
    }
}
