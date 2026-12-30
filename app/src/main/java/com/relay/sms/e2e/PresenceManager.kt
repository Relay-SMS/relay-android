/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.GroupPresenceLastSeenStore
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
 * PERSISTED too, in its own per-member store
 * ([GroupPresenceLastSeenStore]) — the 1:1 store
 * ([PresenceLastSeenStore]) is keyed by conversation id alone
 * and cannot hold a per-member timestamp — so a restart keeps
 * each member's "Last seen …" the same way it keeps a 1:1
 * peer's. The group "Active now" set stays in-memory only,
 * like the 1:1 one. The `presence_snapshot` backfill carries
 * the group half too: entries with a `sender` are per-member
 * ([applyGroupSnapshot]),
 * entries without one stay 1:1 ([applySnapshot]) — so a linked
 * device that missed the live frames still learns the group's
 * last-seen on (re)connect.
 *
 * Last-seen on receipt: a MESSAGE from a peer stamps their
 * last-seen too, not just a presence packet ([onMessageReceived]
 * for 1:1, [onGroupMessageReceived] per member for groups) —
 * sending a text proves the peer was active when they sent it.
 * The stamp uses the message's own time (clamped to the receipt
 * time, forward-only), never marks the peer active, and
 * persists like presence does (1:1 in [PresenceLastSeenStore],
 * group per member in [GroupPresenceLastSeenStore]).
 */
@Singleton
class PresenceManager @Inject constructor(
    @ApplicationScope private val appScope: CoroutineScope,
    // Round 69 — the persisted 1:1 last-seen timestamps, and
    // the persisted per-member group ones
    // ([GroupPresenceLastSeenStore]). Both nullable so a
    // hand-constructed manager in a test can pass null and
    // stay in-memory only; Hilt always provides the real
    // stores in production. NEITHER parameter has a default:
    // with two store parameters, a default on either would
    // risk the round-67 Hilt trap (a second parameterless
    // @Inject constructor), so the hand-constructed call sites
    // pass their nulls explicitly.
    private val lastSeenStore: PresenceLastSeenStore?,
    private val groupLastSeenStore: GroupPresenceLastSeenStore?,
) {
    private val lock = Any()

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

    /**
     * The subset of [activeConversationIds] viewing AT THE
     * BOTTOM ([PresenceState.ViewingBottom]): only these
     * auto-read new arrivals. A scrolled-up peer is active
     * but never in this set. Same expiry as active.
     */
    private val _bottomConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val bottomConversationIds: StateFlow<Set<Long>> = _bottomConversationIds.asStateFlow()

    /** The active-expiry job per conversation. Guarded by [lock]. */
    private val expiryJobs = mutableMapOf<Long, Job>()

    /**
     * When each conversation's last-seen was last persisted.
     * Direct presence heartbeats arrive every ~10s while the
     * peer views the thread (2026-12-29); persisting every
     * beat is write amplification for a timestamp whose
     * in-memory copy is already exact, so VIEWING persists
     * at most once a minute per conversation. A STOP always
     * persists: it is the final word. Guarded by [lock].
     */
    private val lastPersistedMs = mutableMapOf<Long, Long>()

    /**
     * Round 73 — when THIS phone last asked each peer for its
     * boot status: conversation id → the request's epoch millis
     * ([BootStatusRequester] notes it when the request goes
     * out). A STOP arriving inside [PresencePolicy
     * .BOOT_ANSWER_WINDOW_MS] of the note is the answer to
     * that request, not a live "stopped viewing" — see
     * [isBootAnswer]. Guarded by [lock]. In-memory only: a
     * restart clears the notes, and a peer answering after a
     * restart is treated as live (the request itself is
     * once-per-boot, so the window cannot outlive the boot).
     */
    private val bootRequestedAtMs = mutableMapOf<Long, Long>()

    /**
     * Round 73 — the group half of [bootRequestedAtMs]:
     * (group conversation id, canonical member address) → the
     * request's epoch millis. One note per member the request
     * went to. Guarded by [lock]. In-memory only, like the
     * 1:1 notes.
     */
    private val groupBootRequestedAtMs = mutableMapOf<Pair<Long, String>, Long>()

    /**
     * Records a presence packet for [conversationId]: VIEWING
     * stamps the activity time and marks the peer active (and
     * re-arms its expiry), STOP stamps the activity time too —
     * the peer was viewing until now — and clears the active
     * mark at once. Never gated on the toggle (round 72): the
     * toggle controls whether THIS phone sends presence, not
     * whether it shows the peer's. Suspends only to persist the
     * timestamp ([PresenceLastSeenStore.record]).
     *
     * Round 73 — [stampLastSeen] is `false` for a STOP that
     * answers OUR boot request (see [isBootAnswer]): the peer
     * was NOT viewing, so the arrival time is not their
     * last-seen — the active mark is still cleared (they are
     * not viewing now), but the timestamp is left exactly
     * where it was, and nothing is persisted. A VIEWING always
     * stamps (a boot answer is never VIEWING).
     */
    suspend fun onPresenceReceived(
        conversationId: Long,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        stampLastSeen: Boolean = true,
        state: PresenceState? = null,
    ) {
        val effective = state ?: PresenceState.fromViewing(viewing)
        if (effective.viewing) {
            synchronized(lock) {
                _lastSeenMs.value = _lastSeenMs.value + (conversationId to nowMs)
                _activeConversationIds.value = _activeConversationIds.value + conversationId
                _bottomConversationIds.value = if (effective == PresenceState.ViewingBottom) {
                    _bottomConversationIds.value + conversationId
                } else {
                    _bottomConversationIds.value - conversationId
                }
            }
            armExpiry(conversationId, nowMs)
        } else {
            synchronized(lock) {
                expiryJobs.remove(conversationId)?.cancel()
                if (stampLastSeen) {
                    _lastSeenMs.value = _lastSeenMs.value + (conversationId to nowMs)
                }
                _activeConversationIds.value = _activeConversationIds.value - conversationId
                _bottomConversationIds.value = _bottomConversationIds.value - conversationId
            }
        }
        // Round 69 — persist the timestamp so it survives a
        // restart or an install-over. Best-effort: the store is
        // fail-soft internally, and the in-memory value is
        // already set above, so a failed write only loses the
        // cross-restart copy (the next receipt retries it).
        // Round 73 — a boot-answer STOP persists nothing: there
        // is no timestamp to keep.
        val persistDue = synchronized(lock) {
            val lastPersisted = lastPersistedMs[conversationId]
            val due = !effective.viewing ||
                lastPersisted == null ||
                nowMs - lastPersisted >= PERSIST_THROTTLE_MS
            if (due) lastPersistedMs[conversationId] = nowMs
            due
        }
        if ((effective.viewing || stampLastSeen) && persistDue) {
            lastSeenStore?.record(conversationId, nowMs)
        }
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
        states: Map<Long, PresenceState> = emptyMap(),
    ) {
        val activeIds = entries
            .filter { (_, seenAtMs) -> PresencePolicy.isActive(seenAtMs, nowMs) }
            .keys
        // Only an explicit bottom state in the snapshot counts
        // as bottom; an old hub's stateless entry is active
        // (last-seen derived) but never auto-reads.
        val bottomIds = activeIds.filter {
            states[it] == PresenceState.ViewingBottom
        }.toSet()
        synchronized(lock) {
            expiryJobs.values.forEach { it.cancel() }
            expiryJobs.clear()
            _lastSeenMs.value = entries
            _activeConversationIds.value = activeIds
            _bottomConversationIds.value = bottomIds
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
     * mirror of [applySnapshot], on the per-member maps —
     * persisted wholesale too
     * ([GroupPresenceLastSeenStore.replaceAll]), so a linked
     * device keeps the group's last-seen across its own
     * restart and a member the snapshot dropped cannot be
     * resurrected from the persisted copy. The 1:1 snapshot
     * never touches these maps (a 1:1-only snapshot leaves
     * group presence alone). Sender keys are canonicalised, so
     * a snapshot entry in +1 form lands on the same member a
     * live receipt would.
     */
    suspend fun applyGroupSnapshot(
        entries: Map<Pair<Long, String>, Long>,
        nowMs: Long = System.currentTimeMillis(),
        states: Map<Pair<Long, String>, PresenceState> = emptyMap(),
    ) {
        val canonical = entries.mapKeys { (key, _) ->
            key.first to key.second.canonicalPhone()
        }
        val active = canonical
            .filter { (_, seenAtMs) -> PresencePolicy.isActive(seenAtMs, nowMs) }
            .keys
        val canonicalStates = states.mapKeys { (key, _) ->
            key.first to key.second.canonicalPhone()
        }
        val bottom = active.filter {
            canonicalStates[it] == PresenceState.ViewingBottom
        }
        synchronized(lock) {
            groupExpiryJobs.values.forEach { it.cancel() }
            groupExpiryJobs.clear()
            _groupLastSeenMs.value = canonical
            _groupActiveSenders.value = active
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.toSet() }
            _groupBottomSenders.value = bottom
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.toSet() }
        }
        for ((conversationId, sender) in active) {
            armGroupExpiry(conversationId, sender, canonical.getValue(conversationId to sender))
        }
        groupLastSeenStore?.replaceAll(canonical)
    }

    /**
     * The group last-seen map for the `presence_snapshot`
     * backfill: the persisted per-member timestamps merged
     * with the in-memory map, in-memory winning on conflict
     * (a receipt that landed after the last persisted write —
     * or before hydration finished — is the newer value).
     * Reading the store here, not just the in-memory map, is
     * what carries restored entries into a snapshot requested
     * in the window between a hub restart and hydration
     * completing: without it that snapshot would carry no
     * group entries and the receiver would clear its group
     * state wholesale. A store read failure THROWS (the
     * store's throwing [GroupPresenceLastSeenStore.snapshot]),
     * so the caller skips the frame instead of sending a
     * group-empty snapshot — the same rule the 1:1 half
     * follows. With no store (a hand-constructed manager),
     * the in-memory map alone is the snapshot.
     */
    suspend fun groupLastSeenSnapshot(): Map<Pair<Long, String>, Long> {
        val persisted = groupLastSeenStore?.snapshot() ?: emptyMap()
        return persisted + _groupLastSeenMs.value
    }

    /**
     * The 1:1 last-seen map for the `presence_snapshot`
     * backfill: persisted merged with in-memory, in-memory
     * winning — the group half's rule. Reading the persisted
     * store alone omitted stamps whose fail-soft DataStore
     * write had not landed (or failed), so the phone header
     * showed last-seen while desktop got an empty snapshot
     * (Kristin 2026-12-04). A store read failure THROWS, so
     * the caller skips the frame, like the group half.
     */
    suspend fun lastSeenSnapshot(): Map<Long, Long> {
        val persisted = lastSeenStore?.snapshot() ?: emptyMap()
        return persisted + _lastSeenMs.value
    }

    /** For tests: whether [conversationId]'s peer is viewing right now. */
    fun isActive(conversationId: Long): Boolean =
        _activeConversationIds.value.contains(conversationId)

    /** Whether [conversationId]'s peer is viewing at the bottom. */
    fun isBottom(conversationId: Long): Boolean =
        _bottomConversationIds.value.contains(conversationId)

    /**
     * The live state for the snapshot backfill: bottom/scrolled
     * while active, null when not active (no state to carry).
     */
    fun activeStateFor(conversationId: Long): PresenceState? = when {
        isBottom(conversationId) -> PresenceState.ViewingBottom
        isActive(conversationId) -> PresenceState.ViewingScrolled
        else -> null
    }

    /** Group twin of [activeStateFor], per member. */
    fun activeGroupStateFor(conversationId: Long, senderAddress: String): PresenceState? = when {
        isGroupMemberBottom(conversationId, senderAddress) -> PresenceState.ViewingBottom
        isGroupMemberActive(conversationId, senderAddress) -> PresenceState.ViewingScrolled
        else -> null
    }

    /** For tests: the last activity timestamp for [conversationId], or null. */
    fun lastSeenMsFor(conversationId: Long): Long? = _lastSeenMs.value[conversationId]

    /**
     * Round 72 — the last activity timestamp per GROUP member:
     * (conversation id, canonical sender address) → the last
     * VIEWING (or STOP) received from that member in that
     * group. Persisted per member
     * ([GroupPresenceLastSeenStore]) and hydrated at startup,
     * like the 1:1 map (see the class KDoc).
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

    /** Group twin of [bottomConversationIds]: members at the bottom, per group. */
    private val _groupBottomSenders = MutableStateFlow<Map<Long, Set<String>>>(emptyMap())
    val groupBottomSenders: StateFlow<Map<Long, Set<String>>> = _groupBottomSenders.asStateFlow()

    /** The group active-expiry job per (conversation, sender). Guarded by [lock]. */
    private val groupExpiryJobs = mutableMapOf<Pair<Long, String>, Job>()

    init {
        // Round 69 — hydrate the last-seen maps from the stores
        // once, at startup: the timestamps survived the restart
        // (or install-over) and the header can show "Last seen
        // …" before the peer's next VIEWING — per member for
        // groups, from [GroupPresenceLastSeenStore]. In-memory
        // wins on conflict: a presence that landed between
        // construction and this load is newer than anything
        // persisted, so the merge keeps it. The active sets are
        // NOT hydrated — they stay in-memory only, by design
        // (see the class KDoc). The block sits after every
        // state property above, so a load that completes on
        // another thread the instant it is launched can never
        // touch an uninitialised map.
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
        groupLastSeenStore?.let { store ->
            appScope.launch {
                runCatching { store.flow.first() }.onSuccess { persisted ->
                    if (persisted.isNotEmpty()) {
                        synchronized(lock) {
                            _groupLastSeenMs.value = persisted + _groupLastSeenMs.value
                        }
                    }
                }
            }
        }
    }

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
     * Suspends only to persist the timestamp
     * ([GroupPresenceLastSeenStore.record]), like the 1:1 path.
     *
     * Round 73 — [stampLastSeen] is `false` for a STOP that
     * answers OUR boot request (see [isGroupBootAnswer]): the
     * member was NOT viewing, so the arrival time is not their
     * group last-seen — the active mark is still cleared, but
     * the timestamp is left exactly where it was, and nothing
     * is persisted. A VIEWING always stamps (a boot answer is
     * never VIEWING).
     */
    suspend fun onGroupPresenceReceived(
        conversationId: Long,
        senderAddress: String,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        stampLastSeen: Boolean = true,
        state: PresenceState? = null,
    ) {
        val sender = senderAddress.canonicalPhone()
        val key = conversationId to sender
        val effective = state ?: PresenceState.fromViewing(viewing)
        if (effective.viewing) {
            synchronized(lock) {
                _groupLastSeenMs.value = _groupLastSeenMs.value + (key to nowMs)
                _groupActiveSenders.value = _groupActiveSenders.value +
                    (conversationId to ((_groupActiveSenders.value[conversationId] ?: emptySet()) + sender))
                val bottomNow = _groupBottomSenders.value[conversationId] ?: emptySet()
                val bottomNext = if (effective == PresenceState.ViewingBottom) {
                    bottomNow + sender
                } else {
                    bottomNow - sender
                }
                _groupBottomSenders.value = if (bottomNext.isEmpty()) {
                    _groupBottomSenders.value - conversationId
                } else {
                    _groupBottomSenders.value + (conversationId to bottomNext)
                }
            }
            armGroupExpiry(conversationId, sender, nowMs)
        } else {
            synchronized(lock) {
                groupExpiryJobs.remove(key)?.cancel()
                if (stampLastSeen) {
                    _groupLastSeenMs.value = _groupLastSeenMs.value + (key to nowMs)
                }
                val remaining = (_groupActiveSenders.value[conversationId] ?: emptySet()) - sender
                _groupActiveSenders.value = if (remaining.isEmpty()) {
                    _groupActiveSenders.value - conversationId
                } else {
                    _groupActiveSenders.value + (conversationId to remaining)
                }
                val bottomRemaining =
                    (_groupBottomSenders.value[conversationId] ?: emptySet()) - sender
                _groupBottomSenders.value = if (bottomRemaining.isEmpty()) {
                    _groupBottomSenders.value - conversationId
                } else {
                    _groupBottomSenders.value + (conversationId to bottomRemaining)
                }
            }
        }
        // Persist the timestamp so it survives a restart or an
        // install-over, like the 1:1 path. Best-effort: the
        // store is fail-soft internally, and the in-memory
        // value is already set above, so a failed write only
        // loses the cross-restart copy (the next receipt
        // retries it). A boot-answer STOP persists nothing:
        // there is no timestamp to keep.
        if (effective.viewing || stampLastSeen) {
            groupLastSeenStore?.record(conversationId, sender, nowMs)
        }
    }

    /** For tests: whether [senderAddress] is viewing [conversationId] right now. */
    fun isGroupMemberActive(conversationId: Long, senderAddress: String): Boolean =
        _groupActiveSenders.value[conversationId]?.contains(senderAddress.canonicalPhone()) == true

    /** For tests: the canonical addresses viewing [conversationId] right now. */
    fun groupActiveSendersFor(conversationId: Long): Set<String> =
        _groupActiveSenders.value[conversationId] ?: emptySet()

    /** Whether [senderAddress] is viewing [conversationId] at the bottom. */
    fun isGroupMemberBottom(conversationId: Long, senderAddress: String): Boolean =
        _groupBottomSenders.value[conversationId]
            ?.contains(senderAddress.canonicalPhone()) == true

    /** Whether ANY member is at the bottom of [conversationId] (group live Read). */
    fun anyGroupMemberBottom(conversationId: Long): Boolean =
        _groupBottomSenders.value[conversationId]?.isNotEmpty() == true

    /** The canonical addresses at the bottom of [conversationId] right now. */
    fun groupBottomSendersFor(conversationId: Long): Set<String> =
        _groupBottomSenders.value[conversationId] ?: emptySet()

    /** For tests: the last activity timestamp for [senderAddress] in [conversationId], or null. */
    fun groupLastSeenMsFor(conversationId: Long, senderAddress: String): Long? =
        _groupLastSeenMs.value[conversationId to senderAddress.canonicalPhone()]

    // -- Round 73: boot answers ------------------------------------

    /**
     * Notes that THIS phone asked [conversationId]'s peer for
     * its boot status at [nowMs] (called by
     * [BootStatusRequester] when the request goes out). A STOP
     * arriving inside [PresencePolicy.BOOT_ANSWER_WINDOW_MS]
     * of this note is the answer to that request — see
     * [isBootAnswer]. Overwrites any earlier note for the
     * conversation (one request per boot, so there is only
     * ever one live note).
     */
    fun noteBootRequested(conversationId: Long, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            bootRequestedAtMs[conversationId] = nowMs
        }
    }

    /**
     * The group half of [noteBootRequested]: notes that THIS
     * phone asked [senderAddress] for the boot status of the
     * group thread [conversationId] at [nowMs].
     */
    fun noteGroupBootRequested(
        conversationId: Long,
        senderAddress: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            groupBootRequestedAtMs[conversationId to senderAddress.canonicalPhone()] = nowMs
        }
    }

    /**
     * Whether a STOP arriving at [nowMs] for [conversationId]
     * is the answer to OUR boot request: a request went out
     * within [PresencePolicy.BOOT_ANSWER_WINDOW_MS]. A VIEWING
     * is never a boot answer — callers check that separately
     * — and a STOP outside the window is a live "stopped
     * viewing", stamped as usual. The note is NOT consumed:
     * the peer answers with a STOP and (usually) a last-viewed
     * frame, and both land inside the same window.
     */
    fun isBootAnswer(conversationId: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val requestedAtMs = synchronized(lock) { bootRequestedAtMs[conversationId] }
            ?: return false
        return nowMs - requestedAtMs <= PresencePolicy.BOOT_ANSWER_WINDOW_MS
    }

    /**
     * The group half of [isBootAnswer]: whether a STOP arriving
     * at [nowMs] from [senderAddress] in [conversationId] is
     * the answer to OUR boot request to that member.
     */
    fun isGroupBootAnswer(
        conversationId: Long,
        senderAddress: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val requestedAtMs = synchronized(lock) {
            groupBootRequestedAtMs[conversationId to senderAddress.canonicalPhone()]
        } ?: return false
        return nowMs - requestedAtMs <= PresencePolicy.BOOT_ANSWER_WINDOW_MS
    }

    /**
     * Records the PEER's reported last-viewed time for
     * [conversationId] ([reportedAtMs], from a last-viewed
     * frame — see [LastViewedPacket]): the boot answer's real
     * last-seen, NOT the arrival time. The reported time only
     * ever moves the timestamp FORWARD: a newer live signal
     * (a VIEWING or STOP that landed after the peer last
     * viewed, or a wrong boot stamp from the old bug, which
     * stamped arrival time) must not be regressed by an older
     * report. The winner is persisted, like every other
     * last-seen write. Never marks the peer active: the
     * reported time is in the past by definition, and the
     * STOP that travels with the frame already cleared the
     * active mark.
     */
    suspend fun recordReportedLastSeen(conversationId: Long, reportedAtMs: Long) {
        val current = synchronized(lock) { _lastSeenMs.value[conversationId] }
        if (current != null && current >= reportedAtMs) return
        synchronized(lock) {
            _lastSeenMs.value = _lastSeenMs.value + (conversationId to reportedAtMs)
        }
        lastSeenStore?.record(conversationId, reportedAtMs)
    }

    /**
     * The group half of [recordReportedLastSeen]: records the
     * member's reported last-viewed time for [conversationId]
     * ([senderAddress] is canonicalised). Same forward-only
     * rule, never marks the member active, and the winner is
     * persisted, like every other group last-seen write.
     */
    suspend fun recordReportedGroupLastSeen(
        conversationId: Long,
        senderAddress: String,
        reportedAtMs: Long,
    ) {
        val sender = senderAddress.canonicalPhone()
        val key = conversationId to sender
        val current = synchronized(lock) { _groupLastSeenMs.value[key] }
        if (current != null && current >= reportedAtMs) return
        synchronized(lock) {
            _groupLastSeenMs.value = _groupLastSeenMs.value + (key to reportedAtMs)
        }
        groupLastSeenStore?.record(conversationId, sender, reportedAtMs)
    }

    /**
     * Last-seen on receipt: records that [conversationId]'s peer
     * sent a message at [sentAtMs] — the message's own time,
     * when the peer was actually active. The time is clamped to
     * [nowMs] (the receipt time): a peer cannot have been seen
     * in the future, and a skewed send clock must never mark
     * them "Active now" through a negative age. The timestamp
     * only ever moves FORWARD, like [recordReportedLastSeen]:
     * a delayed or re-fed message (the repair re-feeds old
     * fragment sets) must never regress a newer stamp — and a
     * re-feed whose send time predates the current value stamps
     * nothing at all. Never marks the peer active: sending a
     * text proves the peer was active at send time, not that
     * they are viewing the thread now. Persisted, like every
     * other 1:1 last-seen write.
     */
    suspend fun onMessageReceived(
        conversationId: Long,
        sentAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val seenAtMs = minOf(sentAtMs, nowMs)
        val current = synchronized(lock) { _lastSeenMs.value[conversationId] }
        if (current != null && current >= seenAtMs) return
        synchronized(lock) {
            _lastSeenMs.value = _lastSeenMs.value + (conversationId to seenAtMs)
        }
        lastSeenStore?.record(conversationId, seenAtMs)
    }

    /**
     * The group half of [onMessageReceived]: records that
     * [senderAddress] sent a message in [conversationId] at
     * [sentAtMs] (clamped to [nowMs], forward-only, never
     * active — same rules). The address is canonicalised, so
     * the same number in +1 / no-+1 form is one member.
     * Persisted per member, like every other group last-seen
     * write.
     */
    suspend fun onGroupMessageReceived(
        conversationId: Long,
        senderAddress: String,
        sentAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val sender = senderAddress.canonicalPhone()
        val key = conversationId to sender
        val seenAtMs = minOf(sentAtMs, nowMs)
        val current = synchronized(lock) { _groupLastSeenMs.value[key] }
        if (current != null && current >= seenAtMs) return
        synchronized(lock) {
            _groupLastSeenMs.value = _groupLastSeenMs.value + (key to seenAtMs)
        }
        groupLastSeenStore?.record(conversationId, sender, seenAtMs)
    }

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
                        val bottomRemaining =
                            (_groupBottomSenders.value[conversationId] ?: emptySet()) - sender
                        _groupBottomSenders.value = if (bottomRemaining.isEmpty()) {
                            _groupBottomSenders.value - conversationId
                        } else {
                            _groupBottomSenders.value + (conversationId to bottomRemaining)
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
                        _bottomConversationIds.value =
                            _bottomConversationIds.value - conversationId
                    }
                }
            }
        }
    }

    private companion object {
        /** VIEWING last-seen persists at most this often. */
        const val PERSIST_THROTTLE_MS: Long = 60_000L
    }
}
