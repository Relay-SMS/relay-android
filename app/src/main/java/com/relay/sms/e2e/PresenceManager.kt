/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import com.relay.sms.di.ApplicationScope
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
 * Round 71 — the backfill ([applySnapshot]): a linked device
 * runs this same store, fed by the hub's `presence_snapshot`
 * frame on (re)connect instead of by data SMS. The snapshot
 * replaces the last-seen map wholesale (the hub is the source
 * of truth) and re-derives the active set from it, so a tablet
 * that missed the fire-and-forget heartbeats still shows the
 * same "Active now" / "Last seen …" as the phone.
 *
 * Round 72 — sending-only gating: the toggle no longer gates
 * the receive side. Turning presence OFF stops THIS phone
 * sending its own VIEWING / STOP (the send gate lives in the
 * thread ViewModel), but incoming packets still land here, so
 * the header keeps showing the peer's "Active now" / "Last
 * seen …" — the same sending-only rule read receipts already
 * follow. The manager no longer reads settings at all.
 *
 * Round 72 — groups: the store is still keyed by conversation
 * id for 1:1, and per (conversation, sender) for groups (see
 * [onGroupPresenceReceived]) — a group has no single peer, so
 * each member's activity is tracked on their own clock, like
 * group typing ([TypingIndicatorManager]). Group last-seen is
 * IN-MEMORY ONLY: the persisted store ([PresenceLastSeenStore])
 * is keyed by conversation id alone, so it cannot hold a
 * per-member timestamp — a restart drops group last-seen until
 * the member's next VIEWING or STOP (at most one heartbeat
 * interval while they view, and every leave re-stamps it). The
 * `presence_snapshot` backfill carries the group half too:
 * entries with a `sender` are per-member ([applyGroupSnapshot]),
 * entries without one stay 1:1 ([applySnapshot]) — so a linked
 * device that missed the live frames still learns the group's
 * last-seen on (re)connect.
 */
@Singleton
class PresenceManager @Inject constructor(
    @ApplicationScope private val appScope: CoroutineScope,
    // Round 69 — the persisted last-seen timestamps. Nullable
    // with a null default so the existing hand-constructed
    // managers in tests keep compiling (they pass no store and
    // stay in-memory only); Hilt always provides the real store
    // in production. Only this parameter has a default — the
    // other one does not — so no second parameterless @Inject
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
     * mark at once. Never gated on the toggle (round 72): the
     * toggle controls whether THIS phone sends presence, not
     * whether it shows the peer's. Suspends only to persist the
     * timestamp ([PresenceLastSeenStore.record]).
     */
    suspend fun onPresenceReceived(
        conversationId: Long,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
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
     * the store, and the next restart would resurrect them.
     */
    suspend fun applySnapshot(
        entries: Map<Long, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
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

    /**
     * Round 72 — the group presence backfill
     * (`presence_snapshot` entries with a `sender`): replaces
     * the group last-seen map WHOLESALE with [entries]
     * ((conversation id, canonical sender) → the phone's last
     * activity times, used verbatim — never re-stamped with the
     * receipt time). The phone is the source of truth: a member
     * the snapshot does not name drops out of the map, and an
     * empty snapshot clears it.
     *
     * The active set is re-derived from the new map, not left
     * alone: an entry inside [PresencePolicy.ACTIVE_WINDOW_MS]
     * of [nowMs] counts as viewing right now (its expiry is
     * re-armed for a full window, like a fresh heartbeat),
     * everything else drops out of the active set at once. The
     * mirror of [applySnapshot], on the per-member maps — and
     * in-memory only, like every other group write here: no
     * persistence, and the 1:1 snapshot never touches these
     * maps (a 1:1-only snapshot leaves group presence alone).
     */
    fun applyGroupSnapshot(
        entries: Map<Pair<Long, String>, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val active = entries
            .filter { (_, seenAtMs) -> PresencePolicy.isActive(seenAtMs, nowMs) }
            .keys
        synchronized(lock) {
            groupExpiryJobs.values.forEach { it.cancel() }
            groupExpiryJobs.clear()
            _groupLastSeenMs.value = entries
            _groupActiveSenders.value = active
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.toSet() }
        }
        for ((conversationId, sender) in active) {
            armGroupExpiry(conversationId, sender, entries.getValue(conversationId to sender))
        }
    }

    /** For tests: whether [conversationId]'s peer is viewing right now. */
    fun isActive(conversationId: Long): Boolean =
        _activeConversationIds.value.contains(conversationId)

    /** For tests: the last activity timestamp for [conversationId], or null. */
    fun lastSeenMsFor(conversationId: Long): Long? = _lastSeenMs.value[conversationId]

    /**
     * Round 72 — the last activity timestamp per GROUP member:
     * (conversation id, canonical sender address) → the last
     * VIEWING (or STOP) received from that member in that
     * group. In-memory only (see the class KDoc): never
     * persisted, never backfilled by a snapshot.
     */
    private val _groupLastSeenMs = MutableStateFlow<Map<Pair<Long, String>, Long>>(emptyMap())
    val groupLastSeenMs: StateFlow<Map<Pair<Long, String>, Long>> = _groupLastSeenMs.asStateFlow()

    /**
     * Round 72 — the members viewing each group thread right
     * now: conversation id → the canonical addresses with a
     * live VIEWING there. The thread header reads WHO is active
     * from here; the timestamps above feed "Last seen …" once
     * a member drops out.
     */
    private val _groupActiveSenders = MutableStateFlow<Map<Long, Set<String>>>(emptyMap())
    val groupActiveSenders: StateFlow<Map<Long, Set<String>>> = _groupActiveSenders.asStateFlow()

    /** The group active-expiry job per (conversation, sender). Guarded by [lock]. */
    private val groupExpiryJobs = mutableMapOf<Pair<Long, String>, Job>()

    /**
     * Round 72 — records a group presence packet for
     * [conversationId] from [senderAddress] (the data-SMS
     * origin address, or the sync frame's sender on a linked
     * device): VIEWING stamps the member's activity time and
     * marks them active (and re-arms their expiry), STOP stamps
     * the activity time too — the member was viewing until now
     * — and clears their active mark at once. The address is
     * canonicalised, so the same number in +1 / no-+1 form is
     * one member. Never gated on the toggle, like the 1:1 path.
     * Not suspend: nothing here reads settings or persists —
     * group last-seen is in-memory only (see the class KDoc).
     */
    fun onGroupPresenceReceived(
        conversationId: Long,
        senderAddress: String,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val sender = senderAddress.canonicalPhone()
        val key = conversationId to sender
        if (viewing) {
            synchronized(lock) {
                _groupLastSeenMs.value = _groupLastSeenMs.value + (key to nowMs)
                _groupActiveSenders.value = _groupActiveSenders.value +
                    (conversationId to ((_groupActiveSenders.value[conversationId] ?: emptySet()) + sender))
            }
            armGroupExpiry(conversationId, sender, nowMs)
        } else {
            synchronized(lock) {
                groupExpiryJobs.remove(key)?.cancel()
                _groupLastSeenMs.value = _groupLastSeenMs.value + (key to nowMs)
                val remaining = (_groupActiveSenders.value[conversationId] ?: emptySet()) - sender
                _groupActiveSenders.value = if (remaining.isEmpty()) {
                    _groupActiveSenders.value - conversationId
                } else {
                    _groupActiveSenders.value + (conversationId to remaining)
                }
            }
        }
    }

    /** For tests: whether [senderAddress] is viewing [conversationId] right now. */
    fun isGroupMemberActive(conversationId: Long, senderAddress: String): Boolean =
        _groupActiveSenders.value[conversationId]?.contains(senderAddress.canonicalPhone()) == true

    /** For tests: the canonical addresses viewing [conversationId] right now. */
    fun groupActiveSendersFor(conversationId: Long): Set<String> =
        _groupActiveSenders.value[conversationId] ?: emptySet()

    /** For tests: the last activity timestamp for [senderAddress] in [conversationId], or null. */
    fun groupLastSeenMsFor(conversationId: Long, senderAddress: String): Long? =
        _groupLastSeenMs.value[conversationId to senderAddress.canonicalPhone()]

    private fun armGroupExpiry(conversationId: Long, sender: String, seenAtMs: Long) {
        // The same shape as [armExpiry], keyed per member: the
        // remove, the launch and the put are one atomic step
        // under the lock, and the job clears only if nothing
        // newer arrived while it slept. The timestamp is NOT
        // cleared here: expiry only ends "Active now" — "Last
        // seen …" keeps reading it.
        val key = conversationId to sender
        synchronized(lock) {
            groupExpiryJobs.remove(key)?.cancel()
            groupExpiryJobs[key] = appScope.launch {
                delay(PresencePolicy.ACTIVE_WINDOW_MS)
                synchronized(lock) {
                    groupExpiryJobs.remove(key)
                    if (_groupLastSeenMs.value[key] == seenAtMs) {
                        val remaining =
                            (_groupActiveSenders.value[conversationId] ?: emptySet()) - sender
                        _groupActiveSenders.value = if (remaining.isEmpty()) {
                            _groupActiveSenders.value - conversationId
                        } else {
                            _groupActiveSenders.value + (conversationId to remaining)
                        }
                    }
                }
            }
        }
    }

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
