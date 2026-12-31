/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import androidx.annotation.VisibleForTesting
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.ClientConversationStateEntity
import com.relay.sms.data.local.db.entity.ClientSyncStateEntity
import com.relay.sms.data.local.db.entity.ConversationBuiltinCategoryCrossRef
import com.relay.sms.data.local.db.entity.ConversationCategoryCrossRef
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.CustomCategoryEntity
import com.relay.sms.data.local.db.entity.E2eNoticeEntity
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.repository.SyncedConversationResult
import com.relay.sms.di.ApplicationScope
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncWakelock
import com.relay.sms.sync.SyncedConversation
import com.relay.sms.sync.SyncedE2eNotice
import com.relay.sms.sync.SyncedMessage
import com.relay.sms.sync.SyncedPresenceEntry
import com.relay.sms.sync.categoryStorageKey
import com.relay.sms.sync.customCategoryStorageKey
import com.relay.sms.sync.defaultEnglishLabel
import com.relay.sms.sync.parseChatColorArgb
import com.relay.sms.sync.parseCustomFilterWires
import com.relay.sms.sync.toFilterRuleOrNull
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Client mode — the sync phases the UI renders (the desktop's `SyncPhase`). */
enum class ClientSyncPhase {
    /** No run, no prompt: disconnected, or waiting for the first connect. */
    Idle,

    /** First connect to a hub with no stored mode: ask how much to sync. */
    Prompting,

    /** A sync run is streaming. */
    Syncing,

    /**
     * A full sync run parked mid-stream — the device fell asleep
     * or the stream stalled. The counter is kept (never restarted
     * at 0); a resume picks the run up where it stopped.
     */
    Paused,

    /** Caught up; live frames keep the cache fresh. */
    Live,

    /** The run failed (`sync_error`, or the request never went out). */
    Error,
}

/**
 * Client mode — why a full sync run paused. The UI renders the
 * reason; the engine resumes on screen-on for either reason, and
 * on leaving idle mode only for [DEVICE_ASLEEP].
 */
enum class SyncPauseReason {
    /** The device entered Doze idle mode and the app is not battery-exempt. */
    DEVICE_ASLEEP,

    /** No `messages_batch` arrived for 60 s during an active full sync. */
    NO_RESPONSE,
}

/**
 * Client mode — everything the UI needs to render the sync state:
 * the phase, the run progress, the error, the hub's default-SMS
 * role, and the connection. One flow, so the list, the prompt and
 * Linked devices never disagree.
 */
data class ClientSyncUiState(
    val phase: ClientSyncPhase = ClientSyncPhase.Idle,
    /** Messages (or conversations, in `new_only`) stored this run. */
    val imported: Long = 0,
    /** The run's expected total, null until `sync_started` announces it. */
    val total: Long? = null,
    /** True while the current run is a delta (a stored cursor), not a first sync. */
    val isDelta: Boolean = false,
    /** True once the run has lasted past [ClientSyncEngine.DELTA_SYNC_DIALOG_DELAY_MS]. */
    val deltaElapsed: Boolean = false,
    /**
     * Why the run paused, when [phase] is [ClientSyncPhase.Paused].
     * Null otherwise (including while a resume is in flight).
     */
    val pauseReason: SyncPauseReason? = null,
    /** The `sync_error` code, or [ClientSyncEngine.ERROR_NOT_CONNECTED]. Null when no error. */
    val errorCode: String? = null,
    /** The hub's error message, or null (the UI falls back to its default wording). */
    val errorMessage: String? = null,
    /**
     * Client mode C4 — the last `contacts_error` code, or null.
     * Separate from [errorCode] by design: message sync proceeds
     * regardless, and this never touches the sync progress. Cleared
     * by a completed snapshot, a live contact delta, or a wipe.
     */
    val contactsErrorCode: String? = null,
    /** Client mode C4 — the hub's contacts error message, or null. */
    val contactsErrorMessage: String? = null,
    /** Whether the hub app is the phone's default SMS app; null = unknown. */
    val hubIsDefaultSms: Boolean? = null,
    val connection: ClientConnectionState = ClientConnectionState.Disconnected,
    val hubId: String? = null,
    val hubName: String? = null,
    /**
     * Client mode — tablet calls: the live call, or null when no
     * call is live. The incoming-call popup renders from this (an
     * incoming call in [ClientCallPhase.RINGING]); a thread shows
     * its outgoing dial state from it too.
     */
    val call: ClientCallState? = null,
    /**
     * Messaging diagnostics — the hub's latest counts frame
     * (per-address SMS segments included), for the thread
     * header pill. Null until the first frame; kept across
     * a transient disconnect (last-known, like the desktop)
     * and cleared when the link is removed.
     */
    val messagingDiagnostics: SyncProtocol.MessagingDiagnostics? = null,
)

/**
 * Client mode — whether the sync progress shows for this UI state.
 * The desktop's `shouldShowSyncDialog`, ported exactly: a first
 * sync shows at once; a delta shows only once the phone has
 * announced real work (`total > 0`, from `sync_started`) or the run
 * has lasted past the delay — a sub-second empty delta, the usual
 * shape of a brief Wi-Fi blip, never flashes the progress row.
 */
fun shouldShowSyncProgress(ui: ClientSyncUiState): Boolean {
    val total = ui.total
    if (ui.phase != ClientSyncPhase.Syncing || total == null) return false
    if (!ui.isDelta) return true
    return ui.deltaElapsed || total > 0
}

/**
 * Client mode — the sync engine: the desktop's `SyncEngine`
 * (`sync.ts`), ported to the Android cache. One [Mutex] serializes
 * frame handling and the public operations, so a live frame can
 * never interleave with a batch write.
 *
 * The rules it lives by (all ported from the desktop, §7 of the
 * design):
 * - **Cursor.** The global cursor is the max hub message id
 *   DURABLY STORED — never the server's `sync_complete` cursor (a
 *   live message could still be in flight past it). It is
 *   persisted at `sync_complete` and after each live `message_new`,
 *   never per batch: in a full run the first batch already holds
 *   the global max, so a per-batch persist would strand the
 *   unstored history after a crash. The old end is guarded by the
 *   per-conversation frontiers + gap-fill, not by the cursor.
 * - **Frontier.** A stream batch advances a conversation's walk
 *   only when it is a gap-fill reply, a fetch-on-open reply, or a
 *   fresh full sync — never for a delta batch (whose
 *   `has_more: false` says nothing about the unfinished walk).
 * - **Snapshot prune.** On `conversations` with `has_more: false`,
 *   local conversations absent from the snapshot are deleted
 *   (deletions included — there is no tombstone feed). Safe in
 *   delta runs too: the hub always sends the FULL snapshot.
 * - **`unread: 0` is the read signal.** A `conversation_updated`
 *   with zero unread marks the cached messages read (via the
 *   mirror).
 * - **`new_only`.** The `sync_started` cursor is saved immediately
 *   as the "now" baseline — there are no batches to advance it —
 *   and no gap-fill runs (history was declined by choice).
 * - **Pause/resume.** A first full sync can pause — the device
 *   fell asleep (Doze, unexempted) or the stream stalled 60 s —
 *   and resumes where it stopped: the per-batch pause record
 *   ([SyncPauseStore]) survives process death, and the resume
 *   walks the per-conversation frontiers (gap-fill) instead of
 *   re-streaming. The record clears only when the run completes
 *   (or on re-sync, unlink, or a hub change). The service owns
 *   the transport: it disconnects when the phase turns Paused
 *   and reconnects when a resume flips it back to Syncing with
 *   no session ([ClientSyncService]).
 *
 * Started once by [ClientSyncService] before it connects; the
 * engine then follows the connection state (prompt on first
 * connect, delta resume on reconnect) and the frame stream.
 * C4 wires the notifier (a live message notifies) and the contacts
 * sync (snapshot + deltas + lazy avatars); bulk batches still
 * land silently.
 */
@Singleton
class ClientSyncEngine @Inject constructor(
    private val channel: ClientSyncChannel,
    private val mirror: ClientMirror,
    /** Round 36 phase 2 — the note mirror (note frames route here). */
    private val noteMirror: NoteMirror,
    private val stateStore: SyncStateStore,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val linkStore: ClientLinkStore,
    private val wiper: ClientCacheWiper,
    @ApplicationScope private val appScope: CoroutineScope,
    /** Client mode C3 — the send/schedule manager (send acks + schedule acks route here). */
    private val sendManager: ClientSendManager,
    /** Client mode C3 — the write-back sender (`action_result` + `conversation_created` route here). */
    private val actionSender: ClientActionSender,
    /** Client mode C4 — the live-message notifier (only `message_new` notifies). */
    private val notificationRelay: ClientNotificationRelay,
    /** Client mode C4 — contacts snapshot + deltas + lazy avatars. */
    private val contactSync: ClientContactSync,
    /** Client mode C5 — attachment downloads (non-avatar chunks route here). */
    private val downloader: ClientAttachmentDownloader,
    /** Client mode C5 — attachment uploads (`attachment_upload_*` acks route here). */
    private val uploader: ClientAttachmentUploader,
    /** Pause/resume — the durable record of an interrupted full run. */
    private val pauseStore: SyncPauseStore,
    /** Pause/resume — the device-idle + screen-on signals. */
    private val idleMonitor: DeviceIdleMonitor,
    /** Pause/resume — the bounded wakelock held while a run streams. */
    private val wakelock: SyncWakelock,
    /**
     * Round 67 — the linked tablet's optional display-only seams
     * ([ClientDisplaySeams]: the typing store the `typing` frames
     * feed, the category tables the `custom_categories` frames
     * mirror into, and — round 71 — the presence store the
     * `presence` and `presence_snapshot` frames feed). Grouped so
     * this constructor stays under Detekt's LongParameterList
     * threshold (the category DAO pushed it to 20). The seams
     * default to empty (a hand-constructed engine in a test drops
     * all three frame kinds — a display-only miss); Hilt provides
     * the real stores in production. Display only: the client
     * never sends typing or presence and never writes categories
     * back to the hub. Gap 3 — the E2E stores the
     * `e2e_safety_numbers` / `e2e_notices` frames mirror into
     * (peer safety numbers + notice rows). Display-settings sync
     * — the settings source the `display_settings` frames write
     * into (the tablet's own DataStore, so its list re-renders
     * from the hub's display choices); a tablet-side change goes
     * through the action sender instead. Sticker Round B — the
     * pack mirror the `sticker_packs` frames feed (the hub's
     * packs merge into the tablet's own pack store).
     */
    private val displaySeams: ClientDisplaySeams =
        ClientDisplaySeams(
            null, null, null, null, null, null, null, null, null, null, null, null, null,
        ),
) {

    private val _ui = MutableStateFlow(ClientSyncUiState())
    val ui: StateFlow<ClientSyncUiState> = _ui.asStateFlow()

    private val mutex = Mutex()

    @Volatile
    private var started = false

    // -- Run state (all guarded by [mutex]) -------------------------

    private var hubId: String? = null
    private var hubName: String? = null

    /** The stored row for the current hub, mirrored in memory. */
    private var syncState: ClientSyncStateEntity? = null

    private var runMode: String? = null
    private var runIsDelta: Boolean = false

    /**
     * True for a delta run on behalf of a stored `new_only` choice:
     * the request goes out as `full` (the hub streams no message
     * delta — and no offline edit/delete backfill — for `new_only`,
     * it just re-baselines the cursor to now, stranding everything
     * received while away), but gap-fill must still not walk the
     * history the user declined at first connect. Desktop parity:
     * `runSkipGapFill` in `src/lib/sync.ts`.
     */
    private var runSkipGapFill: Boolean = false

    /** Guards the delta-elapsed job against a newer run. */
    private var runToken: Int = 0

    /** The cursor: max hub message id durably stored (in-memory; see the class doc). */
    private var maxStoredId: Long = 0

    /**
     * Notification baseline for the current sync run: the hub's
     * max message id at `sync_started`. A `message_new` at or
     * below it arriving mid-run is history the run is
     * (re)delivering — a resync / reconnect replay — and must
     * never notify. Null between a sync request and its
     * `sync_started`: nothing notifies until the baseline is
     * known. It stays set while live, so later live messages
     * notify as before; a never-stored message delivered while
     * already live also notifies below the baseline (a withheld
     * encrypted-media message whose key just arrived — a genuine
     * first delivery; a replay of a stored row is caught by the
     * mirror's inserted flag).
     */
    private var notifyBaselineId: Long? = null

    /** Round 36 phase 2 — the note cursor: max hub note message id durably stored. */
    private var maxStoredNoteMessageId: Long = 0

    private var imported: Long = 0
    private var total: Long? = null

    /** Hub conversation ids seen in this run's snapshot (null outside a run). */
    private var snapshotIds: MutableSet<Long>? = null

    /** Round 36 phase 2 — hub note ids seen in this run's snapshot (null outside a run). */
    private var snapshotNoteIds: MutableSet<Long>? = null

    /**
     * Entry-delete reconcile: the `note_message_ids` chunks being
     * accumulated per hub note id, until the final chunk
     * (`has_more: false`) triggers the prune.
     */
    private val pendingNoteMessageIds = mutableMapOf<Long, MutableSet<Long>>()

    /** Gap-fill: the incomplete conversations, walked one at a time. */
    private val gapFillQueue: ArrayDeque<Long> = ArrayDeque()
    private var gapFillActive: Boolean = false

    /** Fetch-on-open: hub ids with a page in flight / fetched this app session. */
    private val fetchInFlight: MutableSet<Long> = mutableSetOf()
    private val fetchedThisSession: MutableSet<Long> = mutableSetOf()

    /** A pinned message that has not arrived yet, by hub message id. */
    private val pendingPinned: MutableMap<Long, PendingPin> = mutableMapOf()

    /** Replies waiting for their quote target, by hub target id → local reply ids. */
    private val pendingQuotes: MutableMap<Long, MutableList<Long>> = mutableMapOf()

    private var deltaElapsedJob: Job? = null

    /** The stall watchdog: fires 60 s after the last batch of an active full run. */
    private var stallWatchdogJob: Job? = null

    /**
     * Whether the hub's conversation snapshot finished in the
     * current run (`conversations` with `has_more: false`). A
     * resume gap-fills when it did and re-requests the run when it
     * did not (gap-fill cannot find conversations the snapshot
     * never named). Persisted in the pause record.
     */
    private var snapshotComplete: Boolean = false

    /** True while a resumed run is in progress (its gap-fill is the run). */
    private var resumedRun: Boolean = false

    /** A resume waiting for a live session (set by [resume], consumed by `onConnected`). */
    private var pendingResume: PausedRun? = null

    /** The in-memory mirror of the pause record, while a run is paused. */
    private var pausedRun: PausedRun? = null

    /**
     * The imported count restored from an interrupted run's pause
     * record, consumed by `onSyncStarted` (a fresh full run
     * re-streams from the start; only newly inserted rows advance
     * the counter past this, so it continues instead of
     * restarting at 0).
     */
    private var restoredImported: Long = 0L

    /** Whether this engine currently holds the wakelock (one acquire per run). */
    private var wakelockHeld: Boolean = false

    /**
     * Test hook: the stall watchdog timeout. Production uses
     * [STALL_WATCHDOG_TIMEOUT_MS]; the engine tests disable it
     * (`0`) — `advanceUntilIdle` fast-forwards virtual time past
     * 60 s, which would pause every full run under test. The pause
     * tests keep the real value and drive it with `advanceTimeBy`.
     */
    @VisibleForTesting
    internal var stallWatchdogTimeoutMs: Long = STALL_WATCHDOG_TIMEOUT_MS

    /** A pinned message not yet in the cache: which conversation pins it, and when. */
    private data class PendingPin(val hubConversationId: Long, val pinnedAt: Long?)

    /** What one stored batch contributed: its oldest hub id + how many new rows landed. */
    private data class BatchStored(val minId: Long?, val count: Int)

    /** What one stored wire message contributed: its hub id + whether it was new. */
    private data class StoredMessage(val hubMessageId: Long, val inserted: Boolean)

    /**
     * Starts the engine: follows the connection state and the frame
     * stream. Idempotent — the service calls it on every start.
     * Also picks up the linked hub id from the link store, so
     * Re-sync and the mode choice work even before the first
     * connect of this run (the prompt itself still waits for the
     * connection — it is the connect that asks the question).
     */
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        appScope.launch {
            val link = runCatching { linkStore.snapshot() }.getOrNull()
            mutex.withLock {
                if (hubId == null && link?.hubId != null) {
                    hubId = link.hubId
                    hubName = link.hubName
                    updateUi { it.copy(hubId = hubId, hubName = hubName) }
                }
            }
        }
        appScope.launch {
            channel.state.collect { state -> mutex.withLock { onConnection(state) } }
        }
        appScope.launch {
            channel.frames.collect { frame -> mutex.withLock { onFrame(frame) } }
        }
        // Tablet pack upload — watch the local pack store so
        // an install / rename / remove / reorder while
        // connected reconciles to the hub at once (offline,
        // the durable pending records replay on connect).
        displaySeams.stickerPackMirror?.start(appScope)
        // Pause/resume — the idle monitor drives both triggers and
        // both auto-resumes. Entering idle pauses an active full
        // run only when the app is NOT battery-exempt (the "know"
        // condition); screen-off alone never pauses — there is no
        // screen-off signal here at all, only screen-on, for
        // auto-resume.
        idleMonitor.start()
        appScope.launch {
            idleMonitor.idleChanges.collect { idle ->
                mutex.withLock {
                    if (idle) {
                        if (isActiveFullRun() &&
                            !idleMonitor.isIgnoringBatteryOptimizations()
                        ) {
                            pause(SyncPauseReason.DEVICE_ASLEEP)
                        }
                    } else if (ui.value.phase == ClientSyncPhase.Paused &&
                        ui.value.pauseReason == SyncPauseReason.DEVICE_ASLEEP
                    ) {
                        resumeLocked()
                    }
                }
            }
        }
        appScope.launch {
            idleMonitor.screenOn.collect {
                mutex.withLock {
                    if (ui.value.phase == ClientSyncPhase.Paused) resumeLocked()
                }
            }
        }
    }

    /**
     * The user picked a sync mode in the first-connect prompt.
     * Stores the choice per-hub (cursor `"0"`) and starts the sync.
     * Only from [ClientSyncPhase.Prompting] — a later mode change
     * goes through Re-sync.
     */
    suspend fun chooseMode(mode: String) {
        mutex.withLock {
            val hub = hubId ?: return
            if (ui.value.phase != ClientSyncPhase.Prompting) return
            val state = ClientSyncStateEntity(
                hubId = hub,
                mode = mode,
                globalLastMessageId = "0",
                initialSyncDone = false,
                lastSyncAt = null,
            )
            stateStore.saveSyncState(state)
            syncState = state
            startSync(mode, "0")
        }
    }

    /** Re-issues the sync request after an error (the Retry affordance). */
    suspend fun retry() {
        mutex.withLock {
            val stored = syncState ?: return
            if (ui.value.phase != ClientSyncPhase.Error) return
            startSync(resumeMode(stored), stored.globalLastMessageId)
        }
    }

    /**
     * The mode a resume/retry request carries. `new_only` is a
     * first-connect choice only: once its baseline cursor exists,
     * every later connect must ask for the delta past that cursor,
     * which only `full` streams — re-asking `new_only`
     * re-baselines to "now" and silently drops everything
     * received while away (Kristin 2026-12-11, desktop; same bug
     * here). A `new_only` run interrupted before its baseline
     * landed (cursor still "0", initial sync not done) re-asks
     * `new_only`, so the declined history stays declined.
     */
    private fun resumeMode(stored: ClientSyncStateEntity): String =
        if (stored.mode == SyncProtocol.SyncRequest.NEW_ONLY &&
            !stored.initialSyncDone &&
            stored.globalLastMessageId == "0"
        ) {
            SyncProtocol.SyncRequest.NEW_ONLY
        } else {
            SyncProtocol.SyncRequest.FULL
        }

    /**
     * Client mode C4 — the contacts Retry (Linked devices): re-asks
     * the full contact snapshot without touching messages. The error
     * note stays until a snapshot succeeds (or a live delta lands) —
     * a failed send (offline) leaves it in place.
     */
    suspend fun retryContacts() {
        mutex.withLock {
            contactSync.resetSnapshot()
            channel.send(ClientFrames.encodeContactsRequest())
        }
    }

    /**
     * Client mode — tablet calls: this device asked the hub to dial
     * [number]. Shows the outgoing state at once — the phone's
     * `call_state` follows (`dialing` when the dial lands, `ended`
     * when it is over). Called BEFORE the frame goes out, so the
     * state is visible while the dial is still in flight.
     */
    suspend fun noteDialRequested(number: String) {
        mutex.withLock {
            updateUi {
                it.copy(
                    call = ClientCallState(
                        number = number,
                        incoming = false,
                        phase = ClientCallPhase.DIALING,
                    ),
                )
            }
        }
    }

    /**
     * Client mode — tablet calls: the dial for [number] did not go
     * out (offline, or no `dial_result` in time), so no `call_state`
     * will ever follow it. Clears the outgoing state — but only
     * when it is still THIS dial: a ringing incoming call that
     * arrived meanwhile stays on screen.
     */
    suspend fun noteDialFailed(number: String) {
        mutex.withLock {
            updateUi {
                it.copy(
                    call = it.call?.takeUnless { current ->
                        !current.incoming && current.phase == ClientCallPhase.DIALING &&
                            current.number == number
                    },
                )
            }
        }
    }

    /**
     * "Re-sync messages": wipes the message cache, forgets the sync
     * state, and re-prompts for the mode. The link + TOFU pin are
     * untouched (this is not an unlink), and the schedules this
     * device created survive (the wiper never touches
     * `scheduled_messages`). Works offline — the prompt waits for
     * the connection, like the first-connect prompt.
     */
    suspend fun resync() {
        mutex.withLock {
            resetRunState()
            wiper.wipeMessageCache()
            pauseStore.clear()
            syncState = null
            fetchedThisSession.clear()
            pendingPinned.clear()
            pendingQuotes.clear()
            updateUi {
                it.copy(
                    phase = ClientSyncPhase.Prompting,
                    imported = 0,
                    total = null,
                    isDelta = false,
                    deltaElapsed = false,
                    errorCode = null,
                    errorMessage = null,
                    pauseReason = null,
                    hubIsDefaultSms = null,
                    contactsErrorCode = null,
                    contactsErrorMessage = null,
                    call = null,
                )
            }
        }
    }

    /**
     * Resumes a paused sync run where it stopped (the Resume
     * affordance). No-op unless the phase is Paused. The run
     * restarts from the pause record — the counter continues,
     * never restarts at 0 — and picks each conversation up from
     * its stored frontier (gap-fill), unless the snapshot never
     * finished, in which case the run is re-requested. When no
     * session is live, the phase flips to Syncing at once and the
     * service reconnects (it watches for Syncing + Disconnected);
     * `onConnected` then completes the resume. The pause record
     * is NOT cleared here — a process death mid-resume must still
     * resume — only when the run completes.
     */
    suspend fun resume() {
        mutex.withLock { resumeLocked() }
    }

    /**
     * The resume, under the mutex (called by [resume] and by the
     * auto-resume collectors, which already hold it).
     */
    private suspend fun resumeLocked() {
        if (ui.value.phase != ClientSyncPhase.Paused) return
        val record = pausedRun ?: pauseStore.snapshot()
        if (record == null || record.hubId != hubId) {
            // No record (or a stale one for another hub): nothing
            // to resume — drop back to idle and let the next
            // connect decide (a fresh prompt or a delta).
            if (record != null) pauseStore.clear()
            pausedRun = null
            updateUi { it.copy(phase = ClientSyncPhase.Idle, pauseReason = null) }
            return
        }
        beginResume(record)
        if (channel.state.value is ClientConnectionState.Connected) {
            completeResume(record)
        }
        // Otherwise the service sees Syncing + Disconnected and
        // reconnects; `onConnected` completes the resume.
    }

    /**
     * Fetch-on-open: walks one thread's history from its stored
     * frontier, one page at a time, until complete. The desktop's
     * `fetchThread`: no-op when a fetch is in flight or the thread
     * was fetched this session; a complete thread with cached
     * messages is a no-op; a complete-but-empty thread fetches once
     * per session. [localConversationId] is the local Room id.
     */
    suspend fun fetchThread(localConversationId: Long) {
        mutex.withLock {
            val hubConvId = fetchTarget(localConversationId) ?: return
            val state = stateStore.getConversationState(hubConvId)
            if (state?.historyComplete == true) {
                val cached = messageDao.countForConversation(localConversationId)
                if (cached > 0) return
            }
            fetchInFlight.add(hubConvId)
            requestFetchPage(hubConvId, state?.minSyncedId ?: "0")
        }
    }

    /**
     * The hub id of the thread to fetch, or null when there is
     * nothing to fetch: no hub, unknown thread, already in flight,
     * or already fetched this session.
     */
    private suspend fun fetchTarget(localConversationId: Long): Long? {
        if (hubId == null) return null
        val hubConvId = conversationDao.findById(localConversationId)?.hubConversationId
        if (hubConvId == null || hubConvId in fetchInFlight || hubConvId in fetchedThisSession) {
            return null
        }
        return hubConvId
    }

    // -- Connection -------------------------------------------------

    private suspend fun onConnection(state: ClientConnectionState) {
        when (state) {
            is ClientConnectionState.Connected -> onConnected(state)
            is ClientConnectionState.Removed -> {
                resetRunState()
                pauseStore.clear()
                hubId = null
                hubName = null
                syncState = null
                fetchedThisSession.clear()
                pendingPinned.clear()
                pendingQuotes.clear()
                // Client mode C3 — a create in flight can never answer now.
                actionSender.onSessionEnded()
                // Client mode C4 — avatar downloads belong to the dead
                // session; the hub's contacts error is moot with it.
                contactSync.onSessionEnded()
                // Client mode C5 — attachment downloads + uploads
                // belong to the dead session too.
                downloader.onSessionEnded()
                uploader.onSessionEnded()
                // Tablet pack upload — in-flight uploads belong
                // to the dead session; pending changes replay
                // on the next connect.
                displaySeams.stickerPackMirror?.onDisconnected()
                updateUi {
                    it.copy(
                        phase = ClientSyncPhase.Idle,
                        hubIsDefaultSms = null,
                        hubId = null,
                        hubName = null,
                        pauseReason = null,
                        contactsErrorCode = null,
                        contactsErrorMessage = null,
                        // Client mode — tablet calls: the link is
                        // gone, so a tracked call can never resolve
                        // — its `call_state` `ended` will never
                        // arrive. Clear it instead of stranding the
                        // popup on screen.
                        call = null,
                        messagingDiagnostics = null,
                    )
                }
            }
            // Connecting / Failed / Disconnected: a drop mid-sync
            // goes back to idle (the reconnect resumes from the
            // stored cursor); the hub's default-SMS role is unknown
            // again until the next `sync_started` reports it.
            else -> {
                if (ui.value.phase == ClientSyncPhase.Syncing) {
                    resetRunState()
                    updateUi { it.copy(phase = ClientSyncPhase.Idle) }
                }
                updateUi { it.copy(hubIsDefaultSms = null, call = null) }
                // Client mode C3 — a create in flight can never answer
                // once the session is down (a reconnect starts a new
                // session; the hub's answer to the old one never
                // arrives). The caller retries the create.
                actionSender.onSessionEnded()
                // Client mode C4 — in-flight avatar downloads go back
                // to the queue; the reconnect resumes them.
                contactSync.onSessionEnded()
                // Client mode C5 — in-flight attachment downloads go
                // back to the queue too; in-flight uploads fail (the
                // send path retries them).
                downloader.onSessionEnded()
                uploader.onSessionEnded()
                // Tablet pack upload — same session-end rule as
                // the Removed arm above.
                displaySeams.stickerPackMirror?.onDisconnected()
            }
        }
        // The connection field updates LAST: the service reconnects
        // a resume when it sees Syncing + Disconnected, and
        // updating the connection first would flash that
        // combination on every drop mid-sync (Disconnected lands
        // before the phase resets to Idle) — a spurious reconnect
        // that restarts the manager's backoff loop. With the phase
        // settled first, Syncing + Disconnected only ever means a
        // resume waiting for a session.
        updateUi { it.copy(connection = state) }
    }

    /**
     * Client mode — hub change (fix before the push): wipes the
     * message cache when the connecting hub is not the hub the
     * cache belongs to. Two signals, one wipe: the engine already
     * served another hub this session, or the stored sync state
     * belongs to another hub (re-linked after a restart — the link
     * record already says the new hub, so the session check alone
     * would miss it). A same-hub reconnect wipes nothing: the
     * session hub matches and the stored state is that hub's.
     */
    private suspend fun wipeCacheIfHubChanged(newHubId: String) {
        // A blank id is no hub — the link store only ever persists
        // a real hub id or nothing — so it never counts as a change.
        val hubChangedInSession = !hubId.isNullOrBlank() && hubId != newHubId
        val foreignState = stateStore.listHubIds().any { it != newHubId }
        if (hubChangedInSession || foreignState) {
            wiper.wipeMessageCache()
        }
    }

    private suspend fun onConnected(state: ClientConnectionState.Connected) {
        // Client mode — hub change (fix before the push): a
        // different hub clears the cache and re-prompts (§5.2).
        // The check runs on EVERY connect, not just inside the
        // hub-change branch below: after a restart the engine
        // seeds hubId from the link record, which already says
        // the new hub — the branch alone would miss a re-link.
        // The wipe clears every hub's state, so the load below
        // finds nothing and the prompt shows.
        wipeCacheIfHubChanged(state.hubId)
        if (state.hubId != hubId) {
            // A different hub (or the first connect): its state, its
            // prompt. Fetch + pending state belongs to the old hub.
            resetRunState()
            fetchedThisSession.clear()
            pendingPinned.clear()
            pendingQuotes.clear()
            hubId = state.hubId
            hubName = state.hubName
            syncState = stateStore.getSyncState(state.hubId)
            // Client mode C4 — a different hub is a different address
            // book: its downloads drop, and its contacts error (if
            // any) is the new hub's to report.
            contactSync.onHubChanged()
            // Client mode C5 — a different hub is a different
            // attachment store: its downloads drop too.
            downloader.onHubChanged()
            // A different hub is a different run: the old hub's
            // pause record is moot (its cache is wiped above), and
            // a Paused phase for the old hub must not survive —
            // the new hub prompts or syncs, it never resumes the
            // old hub's run.
            pauseStore.clear()
            updateUi {
                it.copy(
                    phase = ClientSyncPhase.Idle,
                    hubId = hubId,
                    hubName = hubName,
                    pauseReason = null,
                    hubIsDefaultSms = null,
                    contactsErrorCode = null,
                    contactsErrorMessage = null,
                )
            }
        } else if (syncState == null) {
            // Fresh engine, same hub as the link record (hubId was
            // seeded at start, so the branch above never ran): load
            // the stored state, or a restart re-prompts instead of
            // resuming the delta.
            syncState = stateStore.getSyncState(state.hubId)
        }
        // Client mode C4 — connected (again): refused avatars get a
        // fresh start, and the queued downloads resume.
        contactSync.onSessionResumed()
        // Client mode C5 — connected (again): the interrupted
        // attachment downloads resume.
        downloader.onSessionResumed()
        // Tablet pack upload — connected (again): replay the
        // offline pack queue (pending rename / remove /
        // reorder, locally installed packs to announce). The
        // snapshot that follows reconciles whatever the hub
        // already holds.
        displaySeams.stickerPackMirror?.onConnected { text -> channel.send(text) }
        // Pause/resume — a reconnect while Paused must NOT restart
        // the sync: the pause owns the run until a resume (manual
        // or automatic) restarts it. The service normally
        // disconnects on Paused, so this is the defensive path
        // (a connect racing the disconnect).
        if (ui.value.phase == ClientSyncPhase.Paused) return
        // A resume waiting for a session: the service reconnected,
        // so complete it now instead of starting a fresh run.
        pendingResume?.let { record ->
            completeResume(record)
            return
        }
        val stored = syncState
        if (stored == null) {
            // Never synced with this hub — ask how much. A pause
            // record with no sync state is stale (unlink / re-sync
            // wipes the state; the record outlived it) — drop it
            // so a re-link never resumes a wiped run.
            pauseStore.clear()
            pausedRun = null
            updateUi { it.copy(phase = ClientSyncPhase.Prompting) }
            return
        }
        // Restart after a process death mid-run: the pause record
        // decides (parked as Paused, or resumed via gap-fill).
        if (resumeFromPauseRecord(state.hubId)) return
        // Same hub, reconnected after a drop or an error: resume the
        // delta. The phase is usually `live` here — a drop leaves it
        // alone (only a drop mid-sync resets it to `idle`) — so
        // `live` must resume too, or a return home never catches up.
        // `prompting` waits for the user; `syncing` restarts the run
        // (its session died — the disconnect handler normally resets
        // it to idle first, this is the defensive path).
        if (ui.value.phase != ClientSyncPhase.Prompting) {
            startSync(resumeMode(stored), stored.globalLastMessageId)
        }
    }

    // -- Pause / resume ---------------------------------------------

    /**
     * Parks an active full sync run (under the mutex): the
     * watchdog + delta jobs stop, the wakelock releases, the
     * record persists (counter, cursor seed, snapshot flag), and
     * the phase turns Paused. The disconnect is the service's job:
     * it watches the UI state and disconnects the transport when
     * the phase turns Paused (see [ClientSyncService]) — the
     * engine owns no transport handle, and the phase change is
     * the signal. A straggler batch in the window before the
     * disconnect lands is dropped by the Paused guard in
     * [onFrame]. Only an active full run pauses — never a delta,
     * never a live session, never `new_only`.
     */
    private suspend fun pause(reason: SyncPauseReason) {
        if (ui.value.phase != ClientSyncPhase.Syncing) return
        if (runMode != SyncProtocol.SyncRequest.FULL || runIsDelta) return
        val hub = hubId ?: return
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        deltaElapsedJob?.cancel()
        deltaElapsedJob = null
        gapFillQueue.clear()
        gapFillActive = false
        // In-flight fetches belong to the dying session — their
        // replies will never come. A completed fetch stays done
        // for the app session (only a hub change clears it).
        fetchInFlight.clear()
        releaseWakelock()
        val record = PausedRun(
            hubId = hub,
            mode = runMode ?: SyncProtocol.SyncRequest.FULL,
            imported = imported,
            total = total,
            reason = reason,
            pausedAt = System.currentTimeMillis(),
            snapshotComplete = snapshotComplete,
            maxStoredId = maxStoredId,
        )
        pauseStore.save(record)
        pausedRun = record
        updateUi {
            it.copy(phase = ClientSyncPhase.Paused, pauseReason = reason)
        }
        Timber.i(
            "ClientSyncEngine: paused (%s) at %d of %s",
            reason,
            imported,
            total?.toString() ?: "?",
        )
    }

    /**
     * Flips a paused run back to Syncing with its restored counter
     * (under the mutex). The session-dependent half is
     * [completeResume]: inline when already connected, on the next
     * connect otherwise.
     */
    private fun beginResume(record: PausedRun) {
        pendingResume = record
        resumedRun = true
        runMode = record.mode
        runIsDelta = false
        maxStoredId = record.maxStoredId
        imported = record.imported
        total = record.total
        snapshotComplete = record.snapshotComplete
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Syncing,
                imported = imported,
                total = total,
                isDelta = false,
                deltaElapsed = false,
                errorCode = null,
                errorMessage = null,
                pauseReason = null,
            )
        }
    }

    /**
     * Completes a resume on a live session (under the mutex): the
     * snapshot finished, so each conversation picks up from its
     * stored frontier (gap-fill) — completed conversations are
     * never re-requested, unreached ones are walked from `"0"`.
     * When the snapshot never finished, the run is re-requested
     * instead: gap-fill cannot find conversations the snapshot
     * never named, and [startSync] restores the counter from the
     * pause record while re-delivered messages do not re-count.
     * A resumed run with nothing left to fill (the pause landed
     * after the last batch, before `sync_complete`) completes at
     * once.
     */
    private suspend fun completeResume(record: PausedRun) {
        pendingResume = null
        if (record.snapshotComplete) {
            acquireWakelock()
            startStallWatchdog()
            startGapFill()
            if (!gapFillActive) {
                onSyncComplete()
            }
        } else {
            startSync(record.mode, "0")
        }
    }

    /**
     * Restores the Paused UI after a restart, from the stored
     * record (under the mutex). The run waits for auto-resume
     * (leaving idle mode, or screen-on) or a manual Resume.
     */
    private fun restorePaused(record: PausedRun) {
        pausedRun = record
        runMode = record.mode
        runIsDelta = false
        maxStoredId = record.maxStoredId
        imported = record.imported
        total = record.total
        snapshotComplete = record.snapshotComplete
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Paused,
                imported = imported,
                total = total,
                isDelta = false,
                pauseReason = record.reason,
            )
        }
    }

    /**
     * Restart after a process death (or a drop) mid-run: the pause
     * record says whether the run was paused (a reason) or merely
     * interrupted (no reason — a crash or a drop). Returns true
     * when the record decided the connect — parked as Paused
     * (still asleep, unexempted), or resumed via gap-fill. False
     * when there is no record, or the run was merely interrupted:
     * the caller then restarts it normally, and [startSync]
     * restores its counter from the record.
     */
    private suspend fun resumeFromPauseRecord(hubId: String): Boolean {
        val record = pauseStore.snapshot()?.takeIf { it.hubId == hubId } ?: return false
        if (idleMonitor.isDeviceIdleMode() && !idleMonitor.isIgnoringBatteryOptimizations()) {
            // Still asleep: do not restart a run the network
            // cannot serve — park it as paused and wait for the
            // wake, whether it was paused before or merely
            // interrupted by the crash/drop.
            val parked = record.copy(
                reason = SyncPauseReason.DEVICE_ASLEEP,
                pausedAt = System.currentTimeMillis(),
            )
            pauseStore.save(parked)
            restorePaused(parked)
            return true
        }
        if (record.reason == null) return false
        beginResume(record)
        completeResume(record)
        return true
    }

    /**
     * Persists the run's progress after each batch (a small
     * DataStore write per 200-message batch), so the counter is
     * right even after a process death without a pause. The
     * reason stays null — the run is in progress, not parked —
     * except on a resumed run, where the original reason is kept
     * so a second interruption still resumes via gap-fill.
     */
    private suspend fun persistProgress() {
        val hub = hubId ?: return
        pauseStore.save(
            PausedRun(
                hubId = hub,
                mode = runMode ?: SyncProtocol.SyncRequest.FULL,
                imported = imported,
                total = total,
                reason = if (resumedRun) pausedRun?.reason else null,
                pausedAt = System.currentTimeMillis(),
                snapshotComplete = snapshotComplete,
                maxStoredId = maxStoredId,
            ),
        )
    }

    /**
     * True while a full sync run is actively streaming — the only
     * runs that can pause (deltas resume on their own, and a live
     * session has nothing to pause). Both pause triggers share
     * this gate.
     */
    private fun isActiveFullRun(): Boolean =
        ui.value.phase == ClientSyncPhase.Syncing &&
            runMode == SyncProtocol.SyncRequest.FULL && !runIsDelta

    /**
     * (Re)starts the stall watchdog: 60 s without a
     * `messages_batch` during an active full sync pauses the run
     * (`NO_RESPONSE`). 60 s is comfortably above the 30 s
     * heartbeat — a live session proves itself twice over inside
     * the window — and far above a normal inter-batch gap
     * (batches arrive in well under a second on LAN, and the hub
     * streams conversation after conversation without pausing) —
     * so a fire means the stream genuinely stalled, not a slow
     * page. The [runToken] guard keeps a superseded watchdog from
     * pausing a newer run. The job runs in the app scope, so
     * tests drive it with virtual time (`TestScope` +
     * `advanceTimeBy`).
     */
    private fun startStallWatchdog() {
        stallWatchdogJob?.cancel()
        if (stallWatchdogTimeoutMs <= 0L) return
        val token = runToken
        stallWatchdogJob = appScope.launch {
            delay(stallWatchdogTimeoutMs)
            mutex.withLock {
                if (runToken == token && isActiveFullRun()) {
                    pause(SyncPauseReason.NO_RESPONSE)
                }
            }
        }
    }

    /** Acquires the wakelock once per run (balanced by construction — see [releaseWakelock]). */
    private fun acquireWakelock() {
        if (wakelockHeld) return
        wakelockHeld = true
        wakelock.acquire()
    }

    /**
     * Releases the wakelock, once per acquire. The engine holds
     * the lock for one run at a time; the guard keeps a stray
     * second `sync_started` (or a double release) from wedging
     * the reference-counted lock held.
     */
    private fun releaseWakelock() {
        if (!wakelockHeld) return
        wakelockHeld = false
        wakelock.release()
    }

    // -- Runs ---------------------------------------------------------

    /**
     * Starts (or restarts) a sync run. [sinceMessageId] is the
     * stored cursor (`"0"` on a first sync); a non-zero cursor
     * makes it a delta. The request going out is the only
     * fallible step — a dead session surfaces as [ClientSyncPhase.Error]
     * with [ERROR_NOT_CONNECTED], and the reconnect resumes it.
     */
    private suspend fun startSync(mode: String, sinceMessageId: String) {
        resetRunState()
        // Client mode C4 — a run starts: the next contacts snapshot
        // is a fresh set (its prune must not keep numbers from an
        // interrupted earlier snapshot).
        contactSync.resetSnapshot()
        val token = runToken
        runMode = mode
        runIsDelta = sinceMessageId != "0"
        runSkipGapFill = mode == SyncProtocol.SyncRequest.FULL &&
            runIsDelta &&
            syncState?.mode == SyncProtocol.SyncRequest.NEW_ONLY
        maxStoredId = sinceMessageId.toLongOrNull() ?: 0L
        snapshotIds = mutableSetOf()
        // Round 36 phase 2 — the note cursor rides along: a first
        // sync starts it at 0 (like the message cursor), a delta
        // resumes from the stored note cursor.
        maxStoredNoteMessageId = if (sinceMessageId == "0") {
            0L
        } else {
            syncState?.noteLastMessageId?.toLongOrNull() ?: 0L
        }
        snapshotNoteIds = mutableSetOf()
        // A fresh full run picks up the counter of an interrupted
        // run (the per-batch pause-record writes): the hub
        // re-streams from the start, the mirror upserts
        // idempotently, and only newly inserted rows advance the
        // counter past this — so the counter continues instead of
        // restarting at 0. Consumed by `onSyncStarted`.
        restoredImported = if (mode == SyncProtocol.SyncRequest.FULL && sinceMessageId == "0") {
            pauseStore.snapshot()?.takeIf { it.hubId == hubId }?.imported ?: 0L
        } else {
            0L
        }
        imported = restoredImported
        if (mode == SyncProtocol.SyncRequest.FULL && !runIsDelta) startStallWatchdog()
        deltaElapsedJob = appScope.launch {
            delay(DELTA_SYNC_DIALOG_DELAY_MS)
            mutex.withLock {
                if (runToken == token && ui.value.phase == ClientSyncPhase.Syncing) {
                    updateUi { it.copy(deltaElapsed = true) }
                }
            }
        }
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Syncing,
                imported = imported,
                total = null,
                isDelta = runIsDelta,
                deltaElapsed = false,
                errorCode = null,
                errorMessage = null,
                pauseReason = null,
            )
        }
        val cursor = sinceMessageId.takeIf { it != "0" }
        // Round 36 phase 2 — the note cursor travels with the
        // request (null on a first sync, like the message cursor):
        // the hub streams only the note entries above it.
        val noteCursor = if (sinceMessageId == "0") {
            null
        } else {
            syncState?.noteLastMessageId?.takeIf { it != "0" }
        }
        val sent = channel.send(ClientFrames.encodeSyncRequest(mode, cursor, noteCursor))
        if (!sent) {
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            updateUi {
                it.copy(
                    phase = ClientSyncPhase.Error,
                    errorCode = ERROR_NOT_CONNECTED,
                    errorMessage = null,
                )
            }
        }
    }

    /** Resets the per-run state. The stored cursor seeds [maxStoredId] (never below it). */
    private fun resetRunState() {
        runToken++
        runMode = null
        runIsDelta = false
        runSkipGapFill = false
        // A new run has no notification baseline until its
        // `sync_started` lands (see [notifyBaselineId]).
        notifyBaselineId = null
        imported = 0
        total = null
        maxStoredId = syncState?.globalLastMessageId?.toLongOrNull() ?: 0L
        snapshotIds = null
        maxStoredNoteMessageId = syncState?.noteLastMessageId?.toLongOrNull() ?: 0L
        snapshotNoteIds = null
        gapFillQueue.clear()
        gapFillActive = false
        // In-flight fetches belong to the dead session — their
        // replies will never come. A completed fetch stays done for
        // the app session (only a hub change clears it).
        fetchInFlight.clear()
        deltaElapsedJob?.cancel()
        deltaElapsedJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        snapshotComplete = false
        resumedRun = false
        pendingResume = null
        pausedRun = null
        restoredImported = 0L
        releaseWakelock()
    }

    /** Persists the cursor after a live message lands (cheap, one row). */
    private suspend fun persistCursor() {
        val stored = syncState ?: return
        val updated = stored.copy(globalLastMessageId = maxStoredId.toString())
        stateStore.saveSyncState(updated)
        syncState = updated
    }

    /** Round 36 phase 2 — persists the note cursor after a live note entry lands. */
    private suspend fun persistNoteCursor() {
        val stored = syncState ?: return
        val updated = stored.copy(noteLastMessageId = maxStoredNoteMessageId.toString())
        stateStore.saveSyncState(updated)
        syncState = updated
    }

    // -- Frames -----------------------------------------------------

    /** Vault-PIN / entitlement / own-profile frames from the hub. */
    private suspend fun onSyncGateFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.VaultPin -> onVaultPin(frame.value)
            is ServerFrame.LicenseEntitlement ->
                com.relay.sms.licensing.LicenseSync.apply(frame.value)
            is ServerFrame.OwnProfile -> onOwnProfile(frame.value)
            else -> Unit
        }
    }

    private suspend fun onFrame(frame: ServerFrame) {
        // Paused: the stream is dead (the service is disconnecting,
        // or already has) — a straggler run frame must not restart
        // the counter or complete a run that is parked. Live frames
        // (`message_new`, updates, acks) still apply: they are
        // independent of the run.
        if (ui.value.phase == ClientSyncPhase.Paused && isPausedRunFrame(frame)) return
        when (frame) {
            is ServerFrame.SyncStarted -> onSyncStarted(frame.value)
            is ServerFrame.Conversations -> onConversations(frame.value)
            is ServerFrame.MessagesBatch -> onMessagesBatch(frame.value)
            is ServerFrame.SyncComplete -> onSyncComplete()
            is ServerFrame.MessageNew -> onMessageNew(frame.value)
            // E2E edit/delete — one branch for the partial update
            // (edits ride it) and the deletion; the split lives in
            // [onMessageUpdatedOrDeleted].
            is ServerFrame.MessageUpdated,
            is ServerFrame.MessageDeleted,
            is ServerFrame.MessagesDeleted,
            -> onMessageUpdatedOrDeleted(frame)
            is ServerFrame.ConversationUpdated ->
                upsertConversationFrame(frame.value.conversation)

            is ServerFrame.ConversationDeleted -> onConversationDeleted(frame.value)
            is ServerFrame.ConversationCreated -> {
                // Client mode C3 — upsert FIRST, then notify the
                // sender: the create waiter reads the local row by hub
                // id, and it must exist by then.
                upsertConversationFrame(frame.value.conversation)
                actionSender.onConversationCreated(frame.value)
            }

            // Client mode C3 — send + schedule + write-back acks.
            is ServerFrame.MessageSent -> sendManager.onMessageSent(frame.value)
            is ServerFrame.MessageFailed -> sendManager.onMessageFailed(frame.value)
            is ServerFrame.ActionResult -> {
                actionSender.onActionResult(frame.value)
                // Tablet pack upload — the mirror clears the
                // pending pack change this result confirms.
                displaySeams.stickerPackMirror?.onActionResult(frame.value)
            }
            is ServerFrame.MessageScheduled -> sendManager.onMessageScheduled(frame.value)
            is ServerFrame.ScheduleCancelled -> sendManager.onScheduleCancelled(frame.value)

            // Client mode C4 — contacts snapshot + deltas + error.
            is ServerFrame.Contacts -> onContacts(frame.value)
            is ServerFrame.ContactUpdated -> onContactUpdated(frame.value)
            is ServerFrame.ContactDeleted -> contactSync.onContactDeleted(frame.value)
            is ServerFrame.ContactsError -> onContactsError(frame.value)
            is ServerFrame.AttachmentChunk -> onAttachmentChunk(frame)
            is ServerFrame.AttachmentError -> onAttachmentError(frame)

            is ServerFrame.SyncError -> onSyncError(frame.value)
            is ServerFrame.HubStatus -> onHubStatus(frame.value)

            // Round 66 — typing indicators on linked devices:
            // the hub forwards PEER typing state; the store
            // renders it (thread bubble + list dots), exactly
            // like the phone's own receive path.
            is ServerFrame.Typing -> onTyping(frame.value)

            // Round 71 — presence on linked devices: the hub
            // forwards PEER presence state (`presence`) and the
            // backfill snapshot (`presence_snapshot`); the store
            // renders it (thread header "Active now" / "Last
            // seen …"), exactly like the phone's own receive
            // path. One branch for both (keeps this `when` under
            // the complexity cap); the split lives in
            // [onPresenceFrame].
            is ServerFrame.Presence,
            is ServerFrame.PresenceSnapshot,
            // Direct-state sync — the hub's per-peer direct
            // state rides the same branch (one branch keeps
            // this `when` under the complexity cap); the
            // split lives in [onPresenceFrame].
            is ServerFrame.DirectState,
            -> onPresenceFrame(frame)

            // Round 67 item 14 — custom categories on linked
            // devices: the hub's full custom-category state; the
            // tablet mirrors it into its local category tables,
            // so its list renders the same tabs + assignments as
            // the phone's.
            is ServerFrame.CustomCategories,
            is ServerFrame.CustomFilters,
            is ServerFrame.CategoryMutes,
            -> onCategoryFrame(frame)

            // Round 72 — scheduled messages on linked devices:
            // the hub's pending-schedule snapshot
            // (`scheduled_messages`) and the live
            // `scheduled_message_new` /
            // `scheduled_message_cancelled` frames; the mirror
            // feeds the tablet's own scheduled table, so its
            // Scheduled Messages screen shows the phone's
            // schedules exactly like the phone shows them. One
            // branch for all three (keeps this `when` under the
            // complexity cap); the split lives in
            // [onScheduledFrame].
            is ServerFrame.ScheduledMessages,
            is ServerFrame.ScheduledMessageNew,
            is ServerFrame.ScheduledMessageCancelled,
            -> onScheduledFrame(frame)

            // Round 72 — chat backgrounds on linked devices: the
            // hub's `set_chat_background` frames, live and from
            // the snapshot; the applier stores the image and
            // writes the mirror row, so the tablet's thread shows
            // the hub's background exactly like the phone does.
            is ServerFrame.SetChatBackground -> onChatBackground(frame.value)

            // Display-settings sync — the hub's display choices,
            // from the snapshot and live: the tablet writes them
            // into its own settings, so its list renders the
            // same avatars, tabs and preview lines as the phone's.
            is ServerFrame.DisplaySettings,
            is ServerFrame.EncryptionSettings,
            -> onSettingsFrame(frame)

            // Messaging diagnostics — hub counts kept for the
            // thread header pill (see ServerFrameParser).
            is ServerFrame.MessagingDiagnostics -> updateUi {
                it.copy(messagingDiagnostics = frame.value)
            }

            // Vault-PIN sync — the hub's Vault PIN gate state,
            // from the snapshot and live: the tablet stores the
            // verifier (or clears it), so its Vault gate checks
            // the same PIN as the phone's.
            is ServerFrame.VaultPin, is ServerFrame.LicenseEntitlement,
            is ServerFrame.OwnProfile,
            -> onSyncGateFrame(frame)
            is ServerFrame.PeerProfiles -> onPeerProfiles(frame.value)

            // Sticker Round B — the hub's sticker packs, from
            // the snapshot and live: the tablet merges them
            // into its own pack store and pulls the files it is
            // missing, like the desktop. One branch for all
            // three frames (keeps this `when` under the
            // complexity cap); the split lives in
            // [onStickerPackFrame].
            is ServerFrame.StickerPacks,
            is ServerFrame.StickerRecents,
            is ServerFrame.StickerPackFileChunk,
            is ServerFrame.StickerPackFileError,
            is ServerFrame.StickerPackFileRequest,
            is ServerFrame.StickerPackUploadResult,
            -> onStickerPackFrame(frame)

            // Gap 3 — E2E parity on linked devices: the hub's full
            // safety-number set and notice set; the tablet mirrors
            // them into its local peer + notice stores, so its
            // threads show the same system rows and its Details
            // panel reads the same safety number as the phone's.
            // One branch for both (keeps this `when` under the
            // complexity cap); the split lives in [onE2eFrame].
            is ServerFrame.E2eSafetyNumbers,
            is ServerFrame.E2eNotices,
            -> onE2eFrame(frame)

            // Client mode — tablet calls: one branch for all three
            // call frames (keeps this `when` under the complexity
            // cap); the split lives in [onCallFrame].
            is ServerFrame.IncomingCall,
            is ServerFrame.CallState,
            is ServerFrame.DialResult,
            -> onCallFrame(frame)

            // Round 36 phase 2 — notes sync: one branch for all
            // note frames (keeps this `when` under the complexity
            // cap); the split lives in [onNoteFrame].
            is ServerFrame.Notes,
            is ServerFrame.NoteMessagesBatch,
            is ServerFrame.NoteCreated,
            is ServerFrame.NoteNew,
            is ServerFrame.NoteUpdated,
            is ServerFrame.NoteDeleted,
            is ServerFrame.NoteMessageNew,
            is ServerFrame.NoteMessageDeleted,
            is ServerFrame.NoteMessageUpdated,
            is ServerFrame.NoteMessageSaved,
            is ServerFrame.NoteMessageFailed,
            is ServerFrame.NoteMessageIds,
            -> onNoteFrame(frame)

            else -> onOtherFrame(frame)
        }
    }

    /** Whether [frame] is a sync-run frame a paused engine must drop (see [onFrame]). */
    private fun isPausedRunFrame(frame: ServerFrame): Boolean = when (frame) {
        is ServerFrame.SyncStarted,
        is ServerFrame.Conversations,
        is ServerFrame.MessagesBatch,
        is ServerFrame.Notes,
        is ServerFrame.NoteMessagesBatch,
        is ServerFrame.NoteMessageIds,
        is ServerFrame.SyncComplete,
        is ServerFrame.SyncError,
        -> true

        else -> false
    }

    /**
     * Client mode — tablet calls: the live-call frames. The phone
     * reports every transition; the tablet shows the call and can
     * text or dial back — it never answers or ends one.
     */
    private suspend fun onCallFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.IncomingCall -> onIncomingCall(frame.value)
            is ServerFrame.CallState -> onCallState(frame.value)
            is ServerFrame.DialResult -> onDialResult(frame.value)
            is ServerFrame.EndCallResult -> onEndCallResult(frame.value)
            else -> Unit
        }
    }

    /** Client mode — tablet calls: the phone started ringing — show the incoming-call popup. */
    private fun onIncomingCall(value: SyncProtocol.IncomingCall) {
        Timber.i("ClientSyncEngine: incoming call")
        updateUi {
            it.copy(
                call = ClientCallState(
                    number = value.number,
                    incoming = true,
                    phase = ClientCallPhase.RINGING,
                ),
            )
        }
    }

    /**
     * Client mode — tablet calls: the phone's call state changed.
     * `ringing` shows the popup even when `incoming_call` never
     * arrived (a frame dropped, or a reconnect mid-ring);
     * `active` moves the tracked call off-hook (an incoming call
     * answered elsewhere); `dialing` moves it off-hook too — the
     * tablet never has Bluetooth, so the hub's dial signal is the
     * only "our own dial landed" it gets; `ended` dismisses it.
     * An `active`/`dialing` with no tracked call is ignored —
     * a call dialed or answered on the phone itself is nothing to
     * show on the tablet. A blank number keeps the tracked number
     * (the platform reports no number off-hook).
     */
    private fun onCallState(value: SyncProtocol.CallState) {
        when (value.state) {
            SyncProtocol.CallState.RINGING -> updateUi {
                it.copy(
                    call = ClientCallState(
                        number = value.number.ifBlank { it.call?.number.orEmpty() },
                        incoming = true,
                        phase = ClientCallPhase.RINGING,
                    ),
                )
            }

            SyncProtocol.CallState.DIALING,
            SyncProtocol.CallState.ACTIVE,
            -> updateUi {
                val current = it.call ?: return@updateUi it
                it.copy(
                    call = current.copy(
                        number = value.number.ifBlank { current.number },
                        phase = ClientCallPhase.ACTIVE,
                    ),
                )
            }

            SyncProtocol.CallState.ENDED -> updateUi { it.copy(call = null) }
            else -> Timber.d("ClientSyncEngine: ignoring unknown call state %s", value.state)
        }
    }

    /**
     * Client mode — tablet calls: the ack to our `dial_request`.
     * The sender completes the waiting dial; a refusal also clears
     * the outgoing state (the phone never dialed, so no
     * `call_state` will follow). A success leaves the state in
     * place — the off-hook transition arrives as `call_state`.
     */
    private suspend fun onDialResult(value: SyncProtocol.DialResult) {
        actionSender.onDialResult(value)
        if (!value.ok) {
            updateUi {
                it.copy(
                    call = it.call?.takeUnless { current ->
                        !current.incoming && current.phase == ClientCallPhase.DIALING
                    },
                )
            }
        }
    }

    /**
     * Client mode — tablet calls: the hub answered our hangup
     * request. No UI-state change is needed on the ack (unlike a
     * refused dial): the `call_state` `ended` broadcast dismisses
     * the popup, and a refused hangup just leaves it up so the
     * user can tap again.
     */
    private suspend fun onEndCallResult(value: SyncProtocol.EndCallResult) {
        actionSender.onEndCallResult(value)
    }

    /**
     * Everything else: the upload acks (C5 — ready/done/error route
     * to the uploader) and the auth/heartbeat frames (the transport
     * consumes those; they never reach the engine).
     * Unknown/Malformed are dropped — a newer hub may send types this
     * build does not know yet, and that must never break the sync.
     */
    private suspend fun onOtherFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.AttachmentUploadReady -> uploader.onReady(frame.value)
            is ServerFrame.AttachmentUploadDone -> uploader.onDone(frame.value)
            is ServerFrame.AttachmentUploadError -> uploader.onError(frame.value)
            else -> Timber.d("ClientSyncEngine: ignoring %s", frame::class.simpleName)
        }
    }

    /**
     * Client mode C4 — one `contacts` snapshot batch. A completed
     * snapshot clears the contacts error (the address book is whole
     * again); message sync proceeds regardless either way.
     */
    private suspend fun onContacts(value: SyncProtocol.Contacts) {
        if (contactSync.onContacts(value)) clearContactsError()
    }

    /** Client mode C4 — a live contact delta also clears the contacts error. */
    private suspend fun onContactUpdated(value: SyncProtocol.ContactUpdated) {
        contactSync.onContactUpdated(value)
        clearContactsError()
    }

    /**
     * Client mode C4 — the hub cannot sync contacts right now.
     * Separate from `sync_error` by design: message sync proceeds
     * regardless, and this never touches the sync progress. Linked
     * devices shows the reason with a Retry.
     */
    private fun onContactsError(value: SyncProtocol.ContactsError) {
        updateUi {
            it.copy(
                contactsErrorCode = value.code,
                contactsErrorMessage = value.message.ifBlank { null },
            )
        }
    }

    private fun clearContactsError() {
        updateUi { it.copy(contactsErrorCode = null, contactsErrorMessage = null) }
    }

    /**
     * Client mode C4/C5 — one `attachment_chunk`: avatar chunks
     * (`avatar:<number>`) go to the contact sync; the rest go to the
     * attachment downloader.
     */
    private suspend fun onAttachmentChunk(frame: ServerFrame.AttachmentChunk) {
        if (isAvatarAttachmentId(frame.value.attachmentId)) {
            contactSync.onAvatarChunk(frame.value)
        } else {
            downloader.onChunk(frame.value)
        }
    }

    /** Client mode C4/C5 — one `attachment_error`: same routing as [onAttachmentChunk]. */
    private suspend fun onAttachmentError(frame: ServerFrame.AttachmentError) {
        if (isAvatarAttachmentId(frame.value.attachmentId)) {
            contactSync.onAvatarError(frame.value)
        } else {
            downloader.onError(frame.value)
        }
    }

    private suspend fun onSyncStarted(value: SyncProtocol.SyncStarted) {
        val mode = value.mode
        runMode = mode
        // Direct-state sync — a fresh run's snapshot re-fills
        // the hub direct-state set after `sync_complete`, so
        // clear first: a peer the hub no longer reports cannot
        // keep a stale connected state from the last session.
        displaySeams.directStateStore?.clear()
        // Full mode counts messages; `new_only` streams no messages,
        // so it counts conversations instead (else the progress would
        // sit at "0 of N messages" and then complete).
        total = if (mode == SyncProtocol.SyncRequest.NEW_ONLY) {
            value.totalConversations.toLong()
        } else {
            value.totalMessages
        }
        // A restarted full run continues its restored counter (see
        // `startSync`); a fresh run restores 0, as before.
        imported = restoredImported
        restoredImported = 0L
        acquireWakelock()
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Syncing,
                imported = imported,
                total = total,
                hubIsDefaultSms = value.hubIsDefaultSms,
            )
        }
        // Wire freshness (D7): the hub reports its tunnel address on
        // every run — record it, so a later reconnect without fresh
        // discovery still knows the tunnel. A null report is a no-op
        // in the store (never forgets the stored address).
        linkStore.noteTunnelIp(value.hubTunnelIp)
        // The notification baseline: everything the hub already
        // held when this run started is history, however it is
        // delivered (see [notifyBaselineId]).
        notifyBaselineId = value.cursorMessageId.toLongOrNull() ?: maxStoredId
        if (mode == SyncProtocol.SyncRequest.NEW_ONLY) {
            // The "now" baseline: save the cursor immediately —
            // there are no batches to advance it, and everything
            // before "now" is history we chose not to pull.
            val baseline = value.cursorMessageId.toLongOrNull() ?: 0L
            if (baseline > maxStoredId) maxStoredId = baseline
            persistCursor()
            // Round 36 phase 2 — the note cursor baselines the
            // same way (the list streams, the entries don't).
            val noteBaseline = value.cursorNoteMessageId.toLongOrNull() ?: 0L
            if (noteBaseline > maxStoredNoteMessageId) maxStoredNoteMessageId = noteBaseline
            persistNoteCursor()
        }
    }

    private suspend fun onConversations(value: SyncProtocol.Conversations) {
        val snapshot = snapshotIds ?: return
        for (wire in value.conversations) {
            upsertConversationFrame(wire)
            val hubConvId = parseHubId(wire.id) ?: continue
            snapshot.add(hubConvId)
            if (runMode == SyncProtocol.SyncRequest.NEW_ONLY) {
                imported++
                updateUi { it.copy(imported = imported) }
            }
        }
        if (!value.hasMore) {
            snapshotComplete = true
            // Snapshot complete: drop local conversations the hub no
            // longer has. The hub always sends the FULL snapshot
            // (delta runs included), so this is safe on every run.
            val pruned = mirror.pruneSyncedConversations(snapshot)
            if (pruned > 0) {
                Timber.i("ClientSyncEngine: pruned %d conversations absent from the snapshot", pruned)
            }
        }
    }

    private suspend fun onMessagesBatch(value: SyncProtocol.MessagesBatch) {
        // A batch is proof of life: the stall watchdog restarts
        // from it (active full runs only — a delta, a live
        // fetch-on-open reply, or post-complete gap-fill never
        // arms it).
        if (ui.value.phase == ClientSyncPhase.Syncing &&
            runMode == SyncProtocol.SyncRequest.FULL && !runIsDelta
        ) {
            startStallWatchdog()
        }
        val hubConvId = parseHubId(value.conversationId) ?: return
        val isGapFillReply = gapFillActive && gapFillQueue.firstOrNull() == hubConvId
        val isFetchReply = hubConvId in fetchInFlight
        if (value.messages.isEmpty()) {
            onEmptyBatch(hubConvId, isGapFillReply, isFetchReply)
        } else {
            onNonEmptyBatch(value, hubConvId, isGapFillReply, isFetchReply)
        }
    }

    private suspend fun onNonEmptyBatch(
        value: SyncProtocol.MessagesBatch,
        hubConvId: Long,
        isGapFillReply: Boolean,
        isFetchReply: Boolean,
    ) {
        val stored = storeBatchMessages(value.messages)
        // A stream batch only advances the walk when it is a
        // gap-fill reply, a fetch-on-open reply, or a fresh full
        // sync. In a delta run the hub sends only new messages with
        // `has_more: false` — neither the frontier nor the complete
        // flag may move, or an unfinished history would be marked
        // complete. A fetch-on-open reply is an explicit walk from
        // the stored frontier, so it always advances — even in a
        // delta run.
        if (isGapFillReply || isFetchReply || !runIsDelta) {
            setFrontier(hubConvId, stored.minId, complete = !value.hasMore)
        }
        if (runMode != SyncProtocol.SyncRequest.NEW_ONLY) {
            imported += stored.count
            updateUi { it.copy(imported = imported) }
            // A full run persists its progress per batch, so the
            // counter survives a process death without a pause.
            if (ui.value.phase == ClientSyncPhase.Syncing &&
                runMode == SyncProtocol.SyncRequest.FULL && !runIsDelta
            ) {
                persistProgress()
            }
        }
        if (isGapFillReply) advanceGapFill(value, hubConvId, stored.minId)
        if (isFetchReply) advanceFetch(value, hubConvId, stored.minId, isGapFillReply)
    }

    /**
     * An empty page means there is nothing more to walk for this
     * conversation — treat it as complete even if `has_more` is set
     * (a page with rows would have carried them). Except in a delta
     * run, where an empty stream batch says nothing about the
     * unfinished walk — leave the frontier alone and let gap-fill
     * finish it. An empty fetch-on-open reply IS the end of the
     * walk (the hub had nothing before the frontier), so it
     * completes the conversation even in a delta run.
     */
    private suspend fun onEmptyBatch(
        hubConvId: Long,
        isGapFillReply: Boolean,
        isFetchReply: Boolean,
    ) {
        if (isGapFillReply || isFetchReply || !runIsDelta) {
            setFrontier(hubConvId, minSyncedId = null, complete = true)
        }
        if (isGapFillReply) {
            gapFillQueue.removeFirstOrNull()
            pumpGapFill()
        }
        if (isFetchReply) {
            fetchInFlight.remove(hubConvId)
            fetchedThisSession.add(hubConvId)
        }
    }

    /**
     * Stores one batch, oldest id + count out. The cursor advances
     * only after the durable write — per message, as each lands.
     * A message that resolves a pending pin or a pending quote
     * heals it on the spot; a reply whose target has not arrived
     * yet waits in [pendingQuotes].
     */
    private suspend fun storeBatchMessages(messages: List<SyncedMessage>): BatchStored {
        var minId: Long? = null
        var count = 0
        for (wire in messages) {
            val stored = storeOneMessage(wire) ?: continue
            val hubMsgId = stored.hubMessageId
            if (hubMsgId > maxStoredId) maxStoredId = hubMsgId
            if (minId == null || hubMsgId < minId) minId = hubMsgId
            // Only newly inserted rows count: a restarted full run
            // re-streams messages the mirror already holds, and
            // re-counting them would push the counter past the
            // total. Within one run the hub sends each message
            // once, so the count is unchanged there.
            if (stored.inserted) count++
        }
        return BatchStored(minId, count)
    }

    /**
     * Stores one wire message and heals whatever it resolves (a
     * pending pin, a pending quote). Null when the row cannot be
     * stored: the mirror declined, or the id is unparsable.
     */
    private suspend fun storeOneMessage(wire: SyncedMessage): StoredMessage? {
        val result = mirror.upsertSyncedMessage(wire) ?: return null
        val hubMsgId = parseHubId(wire.id) ?: return null
        resolvePendingFor(hubMsgId, result.localId)
        result.unresolvedReplyToHubMessageId?.let { target ->
            pendingQuotes.getOrPut(target) { mutableListOf() }.add(result.localId)
        }
        // Client mode C3 — a batch message carrying a client key is a
        // fired schedule (or our own send, already reconciled by the
        // mirror): the schedule's local row goes SENT.
        wire.clientMessageId?.let { sendManager.onLiveMessage(it) }
        return StoredMessage(hubMsgId, result.inserted)
    }

    /** Gap-fill walks one conversation at a time, oldest page first. */
    private suspend fun advanceGapFill(
        value: SyncProtocol.MessagesBatch,
        hubConvId: Long,
        minId: Long?,
    ) {
        if (value.hasMore) {
            val nextBefore = value.nextBeforeId ?: minId?.toString() ?: "0"
            requestPage(hubConvId, nextBefore)
        } else {
            gapFillQueue.removeFirstOrNull()
            pumpGapFill()
        }
    }

    /**
     * Fetch-on-open walks the same way, but never shares gap-fill's
     * queue. When gap-fill is already walking this conversation its
     * branch requests the next page; the fetch just waits for the
     * final page.
     */
    private suspend fun advanceFetch(
        value: SyncProtocol.MessagesBatch,
        hubConvId: Long,
        minId: Long?,
        isGapFillReply: Boolean,
    ) {
        if (value.hasMore) {
            if (!isGapFillReply) {
                val nextBefore = value.nextBeforeId ?: minId?.toString() ?: "0"
                requestFetchPage(hubConvId, nextBefore)
            }
        } else {
            fetchInFlight.remove(hubConvId)
            fetchedThisSession.add(hubConvId)
        }
    }

    private suspend fun onSyncComplete() {
        // The cursor is the max id WE stored — never the server's
        // cursor (it is deliberately not read: a live message could
        // still be in flight past it, and persisting it would skip
        // that message forever).
        val stored = syncState
        if (stored != null) {
            val updated = stored.copy(
                globalLastMessageId = maxStoredId.toString(),
                noteLastMessageId = maxStoredNoteMessageId.toString(),
                initialSyncDone = true,
                lastSyncAt = System.currentTimeMillis(),
            )
            stateStore.saveSyncState(updated)
            syncState = updated
        }
        deltaElapsedJob?.cancel()
        deltaElapsedJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        releaseWakelock()
        resumedRun = false
        pendingResume = null
        pausedRun = null
        // The run completed: its pause record (if any — a resumed
        // run, or a run whose batches were persisted) is done.
        // Deltas never write one, so they skip the write.
        if (!runIsDelta) pauseStore.clear()
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Live,
                imported = 0,
                total = null,
                isDelta = false,
                deltaElapsed = false,
                pauseReason = null,
            )
        }
        // `new_only` fetches no history by choice — there is nothing
        // to gap-fill, and a delta run resuming a `new_only` choice
        // (`runSkipGapFill`) must not walk the declined history
        // either. Its snapshot rows stay incomplete; fetch-on-open
        // still walks a thread the user actually opens.
        if (runMode != SyncProtocol.SyncRequest.NEW_ONLY && !runSkipGapFill) {
            startGapFill()
        }
    }

    private suspend fun onMessageNew(value: SyncProtocol.MessageNew) {
        val wire = value.message
        val result = mirror.upsertSyncedMessage(wire) ?: return
        val hubMsgId = parseHubId(wire.id) ?: return
        if (hubMsgId > maxStoredId) maxStoredId = hubMsgId
        resolvePendingFor(hubMsgId, result.localId)
        result.unresolvedReplyToHubMessageId?.let { target ->
            pendingQuotes.getOrPut(target) { mutableListOf() }.add(result.localId)
        }
        // Client mode C3 — a live message carrying a client key is a
        // fired schedule (or our own send, already reconciled by the
        // mirror): the schedule's local row goes SENT.
        wire.clientMessageId?.let { sendManager.onLiveMessage(it) }
        persistCursor()
        // Client mode C4 — a live message notifies (bulk batches
        // never do); the relay applies its own gates, the notifier
        // the rest (mute / category / preview). A replay never
        // does: an already-stored row (not inserted), anything
        // before the run's baseline is known, and history at or
        // below the baseline arriving mid-run all land silently
        // (see [notifyBaselineId]).
        val baseline = notifyBaselineId
        val notifyEligible = result.inserted && baseline != null &&
            (hubMsgId > baseline || ui.value.phase == ClientSyncPhase.Live)
        if (notifyEligible) {
            notificationRelay.onLiveMessage(wire, result)
        }
    }

    /**
     * E2E edit/delete — a partial update (an edit rides it as
     * body + edited markers) applies through the mirror; a
     * deletion drops the local copy (the mirror records the
     * tombstone) and forgets any pending pin/quote waiting on
     * it so a later arrival under a reused key cannot pin or
     * quote a ghost.
     */
    private suspend fun onMessageUpdatedOrDeleted(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.MessageUpdated -> mirror.applyMessageUpdated(frame.value)
            is ServerFrame.MessageDeleted -> {
                val hubMessageId = parseHubId(frame.value.messageId)
                if (hubMessageId != null) {
                    pendingPinned.remove(hubMessageId)
                    pendingQuotes.remove(hubMessageId)
                }
                mirror.applyMessageDeleted(frame.value)
            }
            is ServerFrame.MessagesDeleted -> {
                for (row in frame.value.messages) {
                    val hubMessageId = parseHubId(row.messageId) ?: continue
                    pendingPinned.remove(hubMessageId)
                    pendingQuotes.remove(hubMessageId)
                }
                mirror.applyMessagesDeleted(frame.value)
            }

            else -> Unit
        }
    }

    private suspend fun onConversationDeleted(value: SyncProtocol.ConversationDeleted) {
        val hubConvId = parseHubId(value.conversationId) ?: return
        mirror.deleteSyncedConversation(hubConvId)
        gapFillQueue.remove(hubConvId)
        fetchInFlight.remove(hubConvId)
        fetchedThisSession.remove(hubConvId)
        pendingPinned.entries.removeAll { it.value.hubConversationId == hubConvId }
    }

    // -- Notes (round 36 phase 2) -----------------------------------

    /** The note frames: snapshot batches, live pushes, and the save acks. */
    private suspend fun onNoteFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.Notes -> onNotes(frame.value)
            is ServerFrame.NoteMessagesBatch -> onNoteMessagesBatch(frame.value)
            is ServerFrame.NoteCreated -> {
                // Upsert FIRST, then notify the sender: the create
                // waiter reads the local row by hub id, and it must
                // exist by then (the `conversation_created` rule).
                noteMirror.upsertSyncedNote(frame.value.note)
                actionSender.onNoteCreated(frame.value)
            }
            is ServerFrame.NoteNew -> noteMirror.upsertSyncedNote(frame.value.note)
            is ServerFrame.NoteUpdated -> noteMirror.upsertSyncedNote(frame.value.note)
            is ServerFrame.NoteDeleted -> onNoteDeleted(frame.value)
            is ServerFrame.NoteMessageNew -> onNoteMessageNew(frame.value)
            is ServerFrame.NoteMessageDeleted -> onNoteMessageDeleted(frame.value)
            is ServerFrame.NoteMessageUpdated -> {
                // The full edited row lands first; the broadcast is
                // also the edit's success signal (it drops the
                // pending revert — the `action_result` `ok:true`
                // does the same, whichever arrives first).
                noteMirror.upsertSyncedMessage(frame.value.message)
                actionSender.onNoteMessageUpdated(frame.value)
            }
            is ServerFrame.NoteMessageIds -> onNoteMessageIds(frame.value)
            is ServerFrame.NoteMessageSaved -> sendManager.onNoteMessageSaved(frame.value)
            is ServerFrame.NoteMessageFailed -> sendManager.onNoteMessageFailed(frame.value)
            else -> Unit
        }
    }

    /**
     * One batch of the note snapshot: upsert every note, record
     * its hub id. When the snapshot finishes, prune the mirrored
     * notes the hub no longer has (the hub always sends the FULL
     * snapshot, delta runs included, so this is safe on every
     * run). The note count never joins `imported` — the total is
     * SMS messages.
     */
    private suspend fun onNotes(value: SyncProtocol.Notes) {
        val snapshot = snapshotNoteIds ?: return
        for (wire in value.notes) {
            noteMirror.upsertSyncedNote(wire)
            parseHubId(wire.id)?.let { snapshot.add(it) }
        }
        if (!value.hasMore) {
            val pruned = noteMirror.pruneSyncedNotes(snapshot)
            if (pruned > 0) {
                Timber.i("ClientSyncEngine: pruned %d notes absent from the snapshot", pruned)
            }
        }
    }

    /**
     * One page of one note's entries: upsert each, advance the
     * note cursor past the highest id stored. A batch is proof of
     * life (the stall watchdog restarts from it, like a message
     * batch). Note batches never count toward `imported` — the
     * total is SMS messages.
     */
    private suspend fun onNoteMessagesBatch(value: SyncProtocol.NoteMessagesBatch) {
        if (ui.value.phase == ClientSyncPhase.Syncing &&
            runMode == SyncProtocol.SyncRequest.FULL && !runIsDelta
        ) {
            startStallWatchdog()
        }
        for (wire in value.messages) {
            noteMirror.upsertSyncedMessage(wire)
            val hubMsgId = parseHubId(wire.id) ?: continue
            if (hubMsgId > maxStoredNoteMessageId) maxStoredNoteMessageId = hubMsgId
        }
    }

    /** One live note entry: upsert it, advance the note cursor, persist it. No notification. */
    private suspend fun onNoteMessageNew(value: SyncProtocol.NoteMessageNew) {
        val wire = value.message
        noteMirror.upsertSyncedMessage(wire) ?: return
        val hubMsgId = parseHubId(wire.id) ?: return
        if (hubMsgId > maxStoredNoteMessageId) maxStoredNoteMessageId = hubMsgId
        persistNoteCursor()
    }

    private suspend fun onNoteDeleted(value: SyncProtocol.NoteDeleted) {
        val hubNoteId = parseHubId(value.noteId) ?: return
        noteMirror.deleteSyncedNote(hubNoteId)
    }

    /**
     * One chunk of a note's full entry-id set (streamed on every
     * (re)connect): accumulate until the final chunk, then prune
     * the mirrored entries the hub no longer holds — the reconcile
     * for deletions made while this device was away. An
     * unparseable note id drops the frame; unparseable entry ids
     * are skipped (they can never match a mirrored row).
     */
    private suspend fun onNoteMessageIds(value: SyncProtocol.NoteMessageIds) {
        val hubNoteId = parseHubId(value.noteId) ?: return
        val accumulated = pendingNoteMessageIds.getOrPut(hubNoteId) { mutableSetOf() }
        value.messageIds.mapNotNullTo(accumulated) { parseHubId(it) }
        if (value.hasMore) return
        pendingNoteMessageIds.remove(hubNoteId)
        val pruned = noteMirror.pruneSyncedMessages(hubNoteId, accumulated)
        if (pruned > 0) {
            Timber.i(
                "ClientSyncEngine: pruned %d note entries absent from the hub set",
                pruned,
            )
        }
    }

    private suspend fun onNoteMessageDeleted(value: SyncProtocol.NoteMessageDeleted) {
        val hubMsgId = parseHubId(value.messageId) ?: return
        noteMirror.deleteSyncedMessage(hubMsgId)
    }

    private suspend fun onSyncError(value: SyncProtocol.SyncError) {
        deltaElapsedJob?.cancel()
        deltaElapsedJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        releaseWakelock()
        resumedRun = false
        gapFillActive = false
        gapFillQueue.clear()
        // The pause record stays: a retry restores the counter
        // from it (see `startSync`).
        updateUi {
            it.copy(
                phase = ClientSyncPhase.Error,
                imported = 0,
                total = null,
                isDelta = false,
                deltaElapsed = false,
                pauseReason = null,
                errorCode = value.code,
                errorMessage = value.message.ifBlank { null },
            )
        }
    }

    private fun onHubStatus(value: SyncProtocol.HubStatus) {
        updateUi { it.copy(hubIsDefaultSms = value.isDefaultSms) }
        // Wire freshness (D7), as in onSyncStarted: the hub's status
        // carries its tunnel address too. Non-suspend handler, so the
        // store write runs in the app scope.
        appScope.launch { linkStore.noteTunnelIp(value.tunnelIp) }
    }

    /**
     * Round 66 — one `typing` frame from the hub: a PEER is
     * typing (or stopped) in one conversation. The hub id is
     * resolved to the LOCAL row through the mirror's join key
     * ([ConversationDao.findByHubConversationId]); the group /
     * 1:1 split comes from the client's OWN mirror row (more
     * than one address = a group), never from the frame — the
     * frame carries no group flag. Best-effort throughout: a
     * non-numeric id, an unknown conversation, or a missing
     * store drops the frame silently, and a throwing store is
     * swallowed — a bad frame must never take the client down.
     * The frame's `t` is informational only and is NOT passed
     * on: the store expires on its own 10 s clock from receipt
     * (its `nowMs` default), so hub/client clock skew cannot
     * stick or cut an indicator short. The store's toggle gate
     * applies here too — it reads the client's own settings
     * (the same DataStore the hub mode reads; client mode
     * hydrates it the same way), so a linked device with
     * typing indicators off shows nothing.
     */
    private suspend fun onTyping(value: SyncProtocol.Typing) {
        val hubId = value.conversationId.toLongOrNull() ?: return
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return
        val manager = displaySeams.typingManager ?: return
        runCatching {
            if (PhoneAddress.list(row.addressesCsv).size > 1) {
                manager.onGroupTypingReceived(row.id, value.sender, value.typing)
            } else {
                manager.onTypingReceived(row.id, value.typing)
            }
        }
    }

    // -- Round 71: presence frames ---------------------------------

    /**
     * Round 71 — the presence frames, split out of [onFrame] the
     * way [onCallFrame] splits the call frames: one live frame
     * and one backfill snapshot, both feeding the same store.
     */
    private suspend fun onPresenceFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.Presence -> onPresence(frame.value)
            is ServerFrame.PresenceSnapshot -> onPresenceSnapshot(frame.value)
            // Direct-state sync — one peer's hub direct state
            // into the store the thread UI reads. Best-effort:
            // a missing store drops the frame silently.
            is ServerFrame.DirectState ->
                displaySeams.directStateStore
                    ?.apply(frame.value, System.currentTimeMillis())
            else -> Unit
        }
    }

    /**
     * Round 71 — one `presence` frame from the hub: a PEER is
     * viewing (or stopped viewing) one conversation. The hub id
     * is resolved to the LOCAL row through the mirror's join key
     * ([ConversationDao.findByHubConversationId]), like
     * [onTyping]. Best-effort throughout: a non-numeric id, an
     * unknown conversation, or a missing store drops the frame
     * silently, and a throwing store is swallowed — a bad frame
     * must never take the client down. The frame's `t` is
     * informational only and is NOT passed on: the store stamps
     * its own receipt clock (its `nowMs` default), so hub/client
     * clock skew cannot stick or cut an indicator short.
     * Receiving is never gated on this device's own toggle
     * (round 72): the toggle controls whether this device
     * SENDS presence, not whether it shows the hub's.
     *
     * Round 72 — groups route per-member: a frame for a group
     * row lands in the store keyed by the frame's sender
     * ([PresenceManager.onGroupPresenceReceived]), so the
     * tablet's group thread shows WHO is viewing; a 1:1 row
     * keeps the existing path. The `presence` frame already
     * carried the sender, so no wire change was needed for
     * the live half.
     */
    private suspend fun onPresence(value: SyncProtocol.Presence) {
        val hubId = value.conversationId.toLongOrNull() ?: return
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return
        val manager = displaySeams.presenceManager ?: return
        val state = com.relay.sms.e2e.PresenceState.fromWireName(value.state)
            ?: com.relay.sms.e2e.PresenceState.fromViewing(value.viewing)
        if (PhoneAddress.list(row.addressesCsv).size > 1) {
            runCatching {
                manager.onGroupPresenceReceived(
                    row.id,
                    value.sender,
                    value.viewing,
                    state = state,
                )
            }
        } else {
            runCatching {
                manager.onPresenceReceived(row.id, value.viewing, state = state)
            }
        }
        // The forwarded read claim marks our outgoing read
        // locally too (the hub marks its copy and syncs it;
        // this keeps the tablet instant either way).
        val readUpTo = value.readUpTo ?: 0L
        if (readUpTo > 0L) {
            runCatching {
                val cutoff = value.e2eMessageId
                    ?.let { messageDao.findByE2eMessageId(it) }
                    ?.firstOrNull {
                        it.conversationId == row.id &&
                            it.direction == com.relay.sms.domain.model.MessageDirection.OUTGOING
                    }
                    ?.date
                    ?: (readUpTo + 999L)
                messageDao.markOutgoingReadUpTo(
                    row.id,
                    cutoff,
                    System.currentTimeMillis(),
                )
            }
        }
    }

    /**
     * Round 71 — one `presence_snapshot` frame from the hub: the
     * phone's full per-conversation last-seen map, sent on every
     * (re)connect. Each entry resolves hub → local through the
     * mirror's join key ([ConversationDao
     * .findByHubConversationId]); the resolved map replaces the
     * store wholesale ([PresenceManager.applySnapshot]) — the
     * phone is the source of truth, so conversations the snapshot
     * does not name drop out, and an empty snapshot clears the
     * map. Best-effort per entry ([collectSnapshotEntry]): a
     * non-numeric id, an unknown conversation, or a group drops
     * that one entry silently, never the whole frame — the next
     * snapshot re-sends the full state. A frame arriving before
     * its conversations are mirrored drops those rows only (the
     * snapshot is sent after `sync_complete`, so the
     * conversations are mirrored by the time it lands, like
     * [onCustomCategories]).
     *
     * Round 72 — entries WITH a sender are the group half:
     * each resolves to its group row and lands per-member
     * ([collectGroupSnapshotEntry], [PresenceManager
     * .applyGroupSnapshot]) — the same wholesale rule, on the
     * per-member maps. The hub's group map is persisted per
     * member, so a hub restart no longer empties it: the
     * snapshot carries the restored entries, and applying it
     * persists them wholesale here too, so this device keeps
     * the group's last-seen across its own restart.
     */
    private suspend fun onPresenceSnapshot(value: SyncProtocol.PresenceSnapshot) {
        val manager = displaySeams.presenceManager ?: return
        val resolved = mutableMapOf<Long, Long>()
        val groupResolved = mutableMapOf<Pair<Long, String>, Long>()
        val resolvedStates = mutableMapOf<Long, com.relay.sms.e2e.PresenceState>()
        val groupResolvedStates =
            mutableMapOf<Pair<Long, String>, com.relay.sms.e2e.PresenceState>()
        for (entry in value.entries) {
            if (entry.sender != null) {
                collectGroupSnapshotEntry(entry, groupResolved, groupResolvedStates)
            } else {
                collectSnapshotEntry(entry, resolved, resolvedStates)
            }
        }
        runCatching { manager.applySnapshot(resolved, states = resolvedStates) }
        runCatching {
            manager.applyGroupSnapshot(groupResolved, states = groupResolvedStates)
        }
    }

    /**
     * Round 71 — one snapshot entry's local row. A helper (early
     * `return`s, no loop) so [onPresenceSnapshot] keeps a single
     * jump-free loop for Detekt's LoopWithTooManyJumpStatements:
     * a bad hub id, an unresolvable conversation, or a group
     * drops that one entry silently, never the whole frame.
     */
    private suspend fun collectSnapshotEntry(
        entry: SyncedPresenceEntry,
        resolved: MutableMap<Long, Long>,
        resolvedStates: MutableMap<Long, com.relay.sms.e2e.PresenceState>,
    ) {
        val hubId = entry.conversationId.toLongOrNull() ?: return
        val localId = resolvePresenceRow(hubId)?.id ?: return
        resolved[localId] = entry.lastSeen
        com.relay.sms.e2e.PresenceState.fromWireName(entry.state)
            ?.let { resolvedStates[localId] = it }
    }

    /**
     * Round 72 — one GROUP snapshot entry's local row: the
     * entry carries a sender, so it resolves to its group row
     * (not the 1:1-only [resolvePresenceRow]) and lands
     * per-member. A helper like [collectSnapshotEntry]: a bad
     * hub id, an unresolvable conversation, a 1:1 row (a
     * sender-bearing entry for a 1:1 conversation is a protocol
     * surprise), or a missing sender drops that one entry
     * silently, never the whole frame.
     */
    private suspend fun collectGroupSnapshotEntry(
        entry: SyncedPresenceEntry,
        resolved: MutableMap<Pair<Long, String>, Long>,
        resolvedStates: MutableMap<Pair<Long, String>, com.relay.sms.e2e.PresenceState>,
    ) {
        val sender = entry.sender ?: return
        val hubId = entry.conversationId.toLongOrNull() ?: return
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return
        if (PhoneAddress.list(row.addressesCsv).size <= 1) return
        // Round 72 — the sender arrives in whatever form the hub
        // stored it; canonicalise it here, because
        // [PresenceManager.applyGroupSnapshot] takes canonical
        // senders verbatim and every lookup canonicalises too —
        // a raw +1 sender would never match a lookup.
        val key = row.id to sender.canonicalPhone()
        resolved[key] = entry.lastSeen
        com.relay.sms.e2e.PresenceState.fromWireName(entry.state)
            ?.let { resolvedStates[key] = it }
    }

    /**
     * Round 71 — the hub id → local 1:1 row for a presence
     * frame. Null for an unknown conversation or a group. Used
     * only by the sender-less snapshot path
     * ([collectSnapshotEntry]): a group entry carries a sender
     * and resolves through [collectGroupSnapshotEntry] instead,
     * and a live frame resolves its row directly in
     * [onPresence]. The DAO read is fail-soft: a throwing DAO
     * drops the frame, never the client.
     */
    private suspend fun resolvePresenceRow(hubId: Long): ConversationEntity? {
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return null
        if (PhoneAddress.list(row.addressesCsv).size > 1) return null
        return row
    }

    // -- Round 72: scheduled frames --------------------------------

    /**
     * Round 72 — the scheduled frames, split out of [onFrame] the
     * way [onPresenceFrame] splits the presence frames: one
     * backfill snapshot and two live frames, all feeding the same
     * mirror. Best-effort throughout: a missing mirror drops the
     * frame (a hand-constructed engine in a test has none), and a
     * throwing mirror is swallowed — a bad frame must never take
     * the client down; the next snapshot re-sends the full state.
     */
    private suspend fun onScheduledFrame(frame: ServerFrame) {
        val mirror = displaySeams.scheduledMirror ?: return
        when (frame) {
            is ServerFrame.ScheduledMessages -> runCatching { mirror.applySnapshot(frame.value.entries) }
            is ServerFrame.ScheduledMessageNew -> runCatching { mirror.applyNew(frame.value) }
            is ServerFrame.ScheduledMessageCancelled -> runCatching {
                mirror.applyCancelled(frame.value.messageId)
            }
            else -> Unit
        }
    }

    // -- Round 72: chat background frames --------------------------

    /**
     * Round 72 — one `set_chat_background` frame from the hub:
     * the hub's current background for one conversation, live or
     * from the snapshot. The hub id resolves to the LOCAL row
     * through the mirror's join key ([ConversationDao
     * .findByHubConversationId]), like [onPresence]; the
     * applier stores the image and writes the mirror row, so the
     * thread renders it exactly like the hub does. Best-effort
     * throughout: a non-numeric id, an unknown conversation, a
     * missing applier, or an invalid frame drops the frame
     * silently, and a throwing applier is swallowed — a bad
     * frame must never take the client down; the next snapshot
     * re-sends the full state. The snapshot sends these frames
     * after `sync_complete`, so the conversations are mirrored
     * by the time they land; a frame arriving before its
     * conversation drops that one frame only.
     */
    private suspend fun onChatBackground(value: SyncProtocol.SetChatBackground) {
        val applier = displaySeams.chatBackgroundApplier ?: return
        val hubId = value.conversationId.toLongOrNull() ?: return
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return
        runCatching { applier.apply(row.id, value) }
    }

    // -- Display-settings sync -------------------------------------

    /**
     * Display-settings sync — one `display_settings` frame from
     * the hub: the full display set, written wholesale into the
     * tablet's own settings (hub wins — the same mirror rule as
     * the conversation snapshot prune), so the tablet's list
     * renders the same avatars, tabs and preview lines as the
     * phone's, through the settings flow it already reads. The
     * `preview_lines` is clamped to 1..2 (the parser already
     * rejected anything outside, so this is belt-and-braces for
     * a hand-built frame). Best-effort throughout: a missing
     * seam drops the frame (a hand-constructed engine in a test
     * has none), and a throwing write is swallowed — a bad frame
     * must never take the client down; the next snapshot
     * re-sends the full state.
     */
    private suspend fun onCategoryFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.CustomCategories -> onCustomCategories(frame.value)
            is ServerFrame.CustomFilters -> onCustomFilters(frame.value)
            is ServerFrame.CategoryMutes -> onCategoryMutes(frame.value)
            else -> Unit
        }
    }

    /** Hub category mutes (built-ins + `custom:<id>`), applied wholesale. */
    private suspend fun onCategoryMutes(value: SyncProtocol.CategoryMutes) {
        val settings = displaySeams.settingsSource ?: return
        val builtins = value.mutedCategories.mapNotNull { wire ->
            when (wire) {
                "personal" -> com.relay.sms.domain.categories.MessageCategory.PERSONAL
                "otp" -> com.relay.sms.domain.categories.MessageCategory.OTP
                "promotional" -> com.relay.sms.domain.categories.MessageCategory.PROMOTIONAL
                "transactions" -> com.relay.sms.domain.categories.MessageCategory.TRANSACTIONS
                "other" -> com.relay.sms.domain.categories.MessageCategory.OTHER
                else -> null
            }
        }.toSet()
        val customs = value.mutedCategories.mapNotNull { wire ->
            wire.removePrefix("custom:").toLongOrNull()
                ?.takeIf { wire.startsWith("custom:") }
        }.toSet()
        runCatching {
            settings.update {
                it.copy(
                    conversations = it.conversations.copy(
                        mutedCategories = builtins,
                        mutedCustomCategoryIds = customs,
                    ),
                )
            }
        }
    }

    private suspend fun onSettingsFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.DisplaySettings -> onDisplaySettings(frame.value)
            is ServerFrame.EncryptionSettings -> onEncryptionSettings(frame.value)
            else -> Unit
        }
    }

    private suspend fun onEncryptionSettings(value: SyncProtocol.EncryptionSettings) {
        val settings = displaySeams.settingsSource ?: return
        runCatching {
            settings.update {
                it.copy(
                    sending = it.sending.copy(
                        carrierSafeMode = value.carrierSafeMode,
                        chunkedHdSending = value.hdPhotosVideos,
                    ),
                    encryption = it.encryption.copy(
                        avatarSmsFallback = value.avatarSmsFallback,
                        directExtras = value.directExtras,
                        smsFallbackExtras = value.smsFallbackExtras,
                        plaintextSystemStorage = value.plaintextSystemStorage,
                    ),
                )
            }
        }
    }

    private suspend fun onDisplaySettings(value: SyncProtocol.DisplaySettings) {
        val settings = displaySeams.settingsSource ?: return
        val showWhenEmpty = value.showVaultScheduledWhenEmpty
            ?: (value.showVaultTab || value.showScheduledTab)
        runCatching {
            settings.update {
                it.copy(
                    conversations = it.conversations.copy(
                        showAvatars = value.showAvatars,
                        showCategories = value.showCategories,
                        previewLines = value.previewLines.coerceIn(1, 2),
                        useAddressBookPhotos = value.useAddressBookPhotos,
                        linkPreviewsEnabled = value.linkPreviewsEnabled,
                        showVaultScheduledWhenEmpty = showWhenEmpty,
                    ),
                )
            }
        }
    }

    /**
     * Vault-PIN sync — one `vault_pin` frame from the hub: the
     * full gate state, applied wholesale (hub wins) into the
     * tablet's own [SecurityStore] + settings flag — the same
     * pair the tablet's Vault gate already reads, so the
     * phone's PIN unlocks the tablet's Vault and a PIN change
     * or disable on the phone propagates here. The raw PIN
     * never crosses the link; only the salted verifier does.
     *
     * Ordering mirrors [com.relay.sms.security.VaultPinManager]:
     * enabling writes the verifier first, then flips the flag
     * (never a gate with no verifier behind it); disabling
     * flips the flag first, then clears the verifier. An
     * unchanged verifier is a no-op for the store — in
     * particular it must NOT reset the attempt backoff, or
     * reconnecting would clear a lockout; a changed verifier
     * (PIN changed on the phone) resets the backoff, like a
     * fresh configuration. Best-effort throughout: a missing
     * seam drops the frame (a hand-constructed engine in a
     * test has none), and a throwing write is swallowed — a
     * bad frame must never take the client down; the next
     * snapshot re-sends the full state.
     */
    private suspend fun onVaultPin(value: SyncProtocol.VaultPin) {
        val store = displaySeams.securityStore ?: return
        val settings = displaySeams.settingsSource ?: return
        runCatching {
            val verifier = value.verifier
            if (value.enabled && verifier != null) {
                val salt = java.util.Base64.getDecoder().decode(verifier.saltBase64)
                val hash = java.util.Base64.getDecoder().decode(verifier.hashBase64)
                val current = store.vaultPinSnapshot()
                val unchanged = current != null &&
                    current.salt.contentEquals(salt) &&
                    current.hash.contentEquals(hash) &&
                    current.iterations == verifier.iterations
                if (!unchanged) {
                    store.setVaultPinHash(salt, hash, verifier.iterations)
                    store.clearVaultLockout()
                }
                settings.update {
                    it.copy(security = it.security.copy(vaultPinEnabled = true))
                }
            } else {
                settings.update {
                    it.copy(security = it.security.copy(vaultPinEnabled = false))
                }
                store.clearVaultPin()
            }
        }
    }

    /**
     * Round 74 — profile sync: applies the hub's `own_profile`
     * frame wholesale through the own-profile repository (see
     * [OwnProfileRepository.applySnapshot]) — the hub is the
     * source of truth, so the frame applies unconditionally
     * and is itself the confirmation of a tablet-side
     * `set_profile`. Best-effort throughout: a missing seam
     * drops the frame (a hand-constructed engine in a test
     * has none), and a throwing write is swallowed — a bad
     * frame must never take the client down; the next snapshot
     * re-sends the full profile.
     */
    private suspend fun onOwnProfile(value: SyncProtocol.OwnProfile) {
        val repository = displaySeams.ownProfileRepository ?: return
        runCatching {
            val avatarBytes = value.avatarBase64?.let { b64 ->
                java.util.Base64.getDecoder().decode(b64)
            }
            repository.applySnapshot(
                com.relay.sms.data.local.datastore.OwnProfileStore.OwnProfile(
                    displayName = value.displayName,
                    updatedAtMs = value.updatedAtMs,
                    avatarHashHex = value.avatarHashHex,
                ),
                avatarBytes,
            )
        }
    }

    /**
     * Round 74 — profile sync: applies the hub's `peer_profiles`
     * frame wholesale ([applyPeerProfilesWholesale]): each
     * record through the peer profile store's LWW merge with
     * its inline thumbnail saved beside it, and every local
     * record absent from the frame deleted — the hub is the
     * source of truth, matching the desktop. A missing seam
     * drops the frame; a throwing write is swallowed — the
     * next snapshot re-sends the full set.
     */
    private suspend fun onPeerProfiles(value: SyncProtocol.PeerProfiles) {
        val store = displaySeams.peerProfileStore ?: return
        runCatching { applyPeerProfilesWholesale(store, value) }
    }

    /**
     * Sticker Round B — the pack-sync frames, split out of
     * [onFrame] the way [onE2eFrame] splits the E2E frames:
     * the hub's full pack set merges into the tablet's pack
     * store (missing files requested over the channel), chunk
     * frames assemble into the store, an error drops the
     * partial assembly. Best-effort throughout: a missing seam
     * drops the frame (a hand-constructed engine in a test has
     * none), and the mirror swallows its own failures — a bad
     * frame must never take the client down; the next snapshot
     * re-sends the full set and re-requests what's missing.
     */
    private suspend fun onStickerPackFrame(frame: ServerFrame) {
        val mirror = displaySeams.stickerPackMirror ?: return
        when (frame) {
            is ServerFrame.StickerPacks -> mirror.onStickerPacks(frame.value) { text ->
                channel.send(text)
            }
            is ServerFrame.StickerRecents -> mirror.onStickerRecents(frame.value)
            is ServerFrame.StickerPackFileChunk -> mirror.onStickerPackFileChunk(frame.value)
            is ServerFrame.StickerPackFileError -> mirror.onStickerPackFileError(frame.value)
            is ServerFrame.StickerPackFileRequest -> mirror.onStickerPackFileRequest(
                frame.value,
            ) { text -> channel.send(text) }
            is ServerFrame.StickerPackUploadResult ->
                mirror.onStickerPackUploadResult(frame.value)
            else -> Unit
        }
    }

    // -- Gap 3: E2E frames ---------------------------------------

    /**
     * Gap 3 — the E2E frames, split out of [onFrame] the way
     * [onPresenceFrame] splits the presence frames: the hub's full
     * safety-number set and the full notice set, both mirrored
     * wholesale (the hub is the source of truth — an empty set
     * clears the local one). Best-effort throughout: a missing seam
     * drops the frame (a hand-constructed engine in a test has
     * none), and a throwing store is swallowed — a bad frame must
     * never take the client down; the next snapshot re-sends the
     * full state. The snapshot sends these frames after
     * `sync_complete`, so the conversations are mirrored by the
     * time the notices land; a notice for an unknown conversation
     * drops that one row only. The tablet never runs crypto: the
     * safety number lands as the hub's FORMATTED string, verbatim
     * (the verification sheet reads it directly), and no keys ever
     * cross the link.
     */
    private suspend fun onE2eFrame(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.E2eSafetyNumbers -> {
                val peers = displaySeams.e2ePeerRepository ?: return
                runCatching { peers.mirrorSafetyNumbers(frame.value.peers) }
            }
            is ServerFrame.E2eNotices -> onE2eNotices(frame.value)
            else -> Unit
        }
    }

    /**
     * Gap 3 — one `e2e_notices` frame: the hub's full notice set,
     * mapped to local rows and replaced wholesale in the notice
     * store, so the tablet's threads render the same centered
     * system rows as the phone's. The mapping lives in
     * [mapE2eNotice]: a bad hub id, an unresolvable conversation,
     * or an unknown kind drops that one notice silently, never the
     * whole frame.
     */
    private suspend fun onE2eNotices(value: SyncProtocol.E2eNotices) {
        val store = displaySeams.e2eNoticeStore ?: return
        val entities = value.notices.mapNotNull { notice -> mapE2eNotice(notice) }
        runCatching { store.replaceAll(entities) }
    }

    /**
     * Gap 3 — one `e2e_notices` entry's local row: the hub notice
     * id lands verbatim as the local id; the hub conversation id
     * resolves to the LOCAL row through [ConversationDao
     * .findByHubConversationId], like [onPresenceSnapshot]. A
     * helper (early `return`s, no loop) so [onE2eNotices] keeps a
     * single jump-free loop for Detekt's
     * LoopWithTooManyJumpStatements: a bad hub id, an unresolvable
     * conversation, or an unknown kind drops that one notice
     * silently, never the whole frame.
     */
    private suspend fun mapE2eNotice(notice: SyncedE2eNotice): E2eNoticeEntity? {
        val id = notice.id.toLongOrNull()
        val hubId = notice.conversationId.toLongOrNull()
        if (id == null || hubId == null) return null
        val row = runCatching { conversationDao.findByHubConversationId(hubId) }.getOrNull()
            ?: return null
        val kind = noticeKindFromWire(notice.kind) ?: return null
        return E2eNoticeEntity(
            id = id,
            conversationId = row.id,
            kind = kind,
            date = notice.date,
            // Carrier/call notices carry a timestamp/duration
            // in subject, not an address — canonicalizing it
            // as a phone number would corrupt the expiry.
            subject = when (kind) {
                E2eNoticeKind.CARRIER_BLOCKED,
                E2eNoticeKind.CALL_MISSED,
                E2eNoticeKind.CALL_INCOMING,
                E2eNoticeKind.CALL_OUTGOING,
                // "timerSeconds|self|peer" — not an address;
                // canonicalizing it would corrupt the timer.
                E2eNoticeKind.DISAPPEARING_CHANGED,
                -> notice.subject
                else -> notice.subject?.canonicalPhone()
            },
        )
    }

    /**
     * Gap 3 — the wire kind of one `e2e_notices` entry, or null
     * when the hub sent a kind this build does not know (a future
     * kind renders as nothing, never as the wrong notice — the
     * entity's read fallback to ACTIVATED is for stored rows, not
     * for the wire). The wire strings are the lowercase enum names.
     */
    private fun noticeKindFromWire(wire: String): E2eNoticeKind? = when (wire) {
        "activated" -> E2eNoticeKind.ACTIVATED
        "key_changed" -> E2eNoticeKind.KEY_CHANGED
        "key_changed_verified" -> E2eNoticeKind.KEY_CHANGED_VERIFIED
        "deactivated" -> E2eNoticeKind.DEACTIVATED
        "group_activated" -> E2eNoticeKind.GROUP_ACTIVATED
        "group_deactivated" -> E2eNoticeKind.GROUP_DEACTIVATED
        "group_key_changed" -> E2eNoticeKind.GROUP_KEY_CHANGED
        "group_key_changed_verified" -> E2eNoticeKind.GROUP_KEY_CHANGED_VERIFIED
        "group_member_left" -> E2eNoticeKind.GROUP_MEMBER_LEFT
        "group_left_self" -> E2eNoticeKind.GROUP_LEFT_SELF
        "group_member_rejoined" -> E2eNoticeKind.GROUP_MEMBER_REJOINED
        "carrier_blocked" -> E2eNoticeKind.CARRIER_BLOCKED
        "call_missed" -> E2eNoticeKind.CALL_MISSED
        "call_incoming" -> E2eNoticeKind.CALL_INCOMING
        "call_outgoing" -> E2eNoticeKind.CALL_OUTGOING
        "disappearing_changed" -> E2eNoticeKind.DISAPPEARING_CHANGED
        "direct_connect_failed" -> E2eNoticeKind.DIRECT_CONNECT_FAILED
        "direct_no_internet" -> E2eNoticeKind.DIRECT_NO_INTERNET
        "direct_peer_offline" -> E2eNoticeKind.DIRECT_PEER_OFFLINE
        "direct_media_no_internet" ->
            E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET
        else -> null
    }

    // -- Round 67 item 14: custom categories -----------------------

    /**
     * Round 67 item 14 — one `custom_categories` frame from the
     * hub: the full custom-category state, mirrored wholesale
     * into the tablet's local category tables (hub wins — the
     * same mirror rule as the conversation snapshot prune), so
     * the tablet's list renders the same tabs + assignments as
     * the phone's, through the tables it already reads. The hub
     * conversation ids resolve to LOCAL rows through the mirror's
     * join key ([ConversationDao.findByHubConversationId]); the
     * hub category ids land verbatim as the local ids (they are
     * just keys). Best-effort throughout: a non-numeric id, an
     * unknown conversation, an unknown category key, or a missing
     * DAO drops that row / the frame silently — the next frame
     * re-sends the full state. The snapshot sends this frame
     * after `sync_complete`, so the conversations are mirrored
     * by the time it lands; a frame arriving before its
     * conversations drops those rows only.
     */
    private suspend fun onCustomCategories(value: SyncProtocol.CustomCategories) {
        val dao = displaySeams.customCategorySyncDao ?: return
        val categories = value.categories.mapNotNull { category ->
            val id = category.id.toLongOrNull() ?: return@mapNotNull null
            CustomCategoryEntity(
                id = id,
                name = category.name,
                sortOrder = category.sortOrder,
                colorArgb = category.color.parseChatColorArgb(),
            )
        }
        val knownCategoryIds = categories.map { it.id }.toSet()
        val customRefs = ArrayList<ConversationCategoryCrossRef>()
        val builtinRefs = ArrayList<ConversationBuiltinCategoryCrossRef>()
        for (assignment in value.assignments) {
            collectCategoryRefs(assignment, knownCategoryIds, customRefs, builtinRefs)
        }
        // Relay Pro — the filter rules ride the same frame: each
        // valid rule lands verbatim (hub id as the local id, frame
        // order as creation order); an invalid entry drops alone,
        // never the whole frame. A rule targeting a custom
        // category this frame does not carry still lands (the
        // management screen shows it); matching skips it.
        val filterRules = value.filterRules.mapIndexedNotNull { index, wire ->
            wire.toFilterRuleOrNull()?.let { rule ->
                com.relay.sms.data.local.db.entity.CustomFilterRuleEntity(
                    id = rule.id,
                    matchType = rule.matchType.wireValue,
                    matchValue = rule.matchValue,
                    targetBuiltin = rule.targetBuiltin?.name,
                    targetCustomId = rule.targetCustomId,
                    enabled = rule.enabled,
                    name = rule.name,
                    sortOrder = index,
                )
            }
        }
        runCatching { dao.replaceSynced(categories, customRefs, builtinRefs, filterRules) }
        applyManagedCategorySettings(value)
    }

    /**
     * Categories overhaul — the snapshot's management half
     * (unified order, built-in names/colours, view rules,
     * exclusions, mutes) mirrored into this device's settings,
     * hub wins, so the tablet's pills and views match the
     * phone's. An older hub sends no `builtins`: settings stay
     * as they are. Excluded hub conversation ids translate to
     * local rows; unresolvable ones drop.
     */
    private suspend fun applyManagedCategorySettings(
        value: SyncProtocol.CustomCategories,
    ) {
        if (value.builtins.isEmpty()) return
        val settings = displaySeams.settingsSource ?: return
        suspend fun localIds(hubIds: List<String>): Set<Long> =
            hubIds.mapNotNull { hubId ->
                hubId.toLongOrNull()?.let { id ->
                    runCatching { conversationDao.findByHubConversationId(id) }
                        .getOrNull()?.id
                }
            }.toSet()
        val order = ArrayList<Pair<Int, String>>()
        val onlyUnread = HashSet<String>()
        val hideMuted = HashSet<String>()
        val excluded = HashMap<String, Set<Long>>()
        val names = HashMap<MessageCategory, String>()
        val colors = HashMap<MessageCategory, Int>()
        val mutedBuiltins = HashSet<MessageCategory>()
        for (wire in value.builtins) {
            val category = MessageCategory.fromWireKey(wire.builtin) ?: continue
            val storageKey = category.categoryStorageKey()
            order += wire.sortOrder to storageKey
            if (wire.onlyUnread) onlyUnread += storageKey
            if (!wire.includeMuted) hideMuted += storageKey
            if (wire.muted) mutedBuiltins += category
            if (wire.name.isNotBlank() && wire.name != category.defaultEnglishLabel()) {
                names[category] = wire.name
            }
            wire.color.parseChatColorArgb()?.let { colors[category] = it }
            val local = localIds(wire.excludedConversationIds)
            if (local.isNotEmpty()) excluded[storageKey] = local
        }
        for (wire in value.categories) {
            val id = wire.id.toLongOrNull() ?: continue
            val storageKey = customCategoryStorageKey(id)
            order += wire.sortOrder to storageKey
            if (wire.onlyUnread) onlyUnread += storageKey
            if (!wire.includeMuted) hideMuted += storageKey
            val local = localIds(wire.excludedConversationIds)
            if (local.isNotEmpty()) excluded[storageKey] = local
        }
        // Custom mutes ride `category_mutes`; the snapshot's
        // built-in mutes above are the same state.
        runCatching {
            settings.update {
                it.copy(
                    conversations = it.conversations.copy(
                        categoryOrder = order.sortedBy { pair -> pair.first }
                            .map { pair -> pair.second },
                        builtinCategoryNames = names,
                        builtinCategoryColors = colors,
                        categoryOnlyUnreadKeys = onlyUnread,
                        categoryHideMutedKeys = hideMuted,
                        categoryExcludedConversationIds = excluded,
                        mutedCategories = mutedBuiltins,
                        mutedCustomCategoryIds =
                        it.conversations.mutedCustomCategoryIds.intersect(
                            value.categories.mapNotNull { c -> c.id.toLongOrNull() }
                                .toSet(),
                        ),
                    ),
                )
            }
        }
    }

    /**
     * Relay Pro — one `custom_filters` snapshot from the hub:
     * the full rule set in the canonical shape, mirrored
     * wholesale into the tablet's rule table (hub wins), so
     * its list files conversations exactly like the phone's.
     * Malformed entries drop individually; an empty set clears
     * the mirror. Best-effort, like [onCustomCategories].
     */
    private suspend fun onCustomFilters(value: SyncProtocol.CustomFilters) {
        val dao = displaySeams.customCategorySyncDao ?: return
        val rules = parseCustomFilterWires(value.rules, emptySet()) ?: return
        val entities = rules.mapIndexed { index, rule ->
            com.relay.sms.data.local.db.entity.CustomFilterRuleEntity(
                id = rule.id,
                matchType = rule.matchType.wireValue,
                matchValue = rule.matchValue,
                targetBuiltin = rule.targetBuiltin?.name,
                targetCustomId = rule.targetCustomId,
                enabled = rule.enabled,
                name = rule.name,
                sortOrder = index,
            )
        }
        runCatching { dao.replaceFilterRules(entities) }
    }

    /**
     * Round 67 item 14 — one assignment's cross-ref rows. A helper
     * (early `return`s, no loop) so [onCustomCategories] keeps a
     * single jump-free loop for Detekt's LoopWithTooManyJumpStatements:
     * a bad hub id or an unresolvable conversation drops that one
     * assignment silently, never the whole frame.
     */
    private suspend fun collectCategoryRefs(
        assignment: SyncProtocol.SyncedCategoryAssignment,
        knownCategoryIds: Set<Long>,
        customRefs: MutableList<ConversationCategoryCrossRef>,
        builtinRefs: MutableList<ConversationBuiltinCategoryCrossRef>,
    ) {
        val hubConvId = assignment.conversationId.toLongOrNull() ?: return
        val row = runCatching {
            conversationDao.findByHubConversationId(hubConvId)
        }.getOrNull() ?: return
        for (key in assignment.categories) {
            when {
                key.startsWith("custom:") -> {
                    val categoryId = key.removePrefix("custom:").toLongOrNull()
                    if (categoryId != null && categoryId in knownCategoryIds) {
                        customRefs += ConversationCategoryCrossRef(row.id, categoryId)
                    }
                }
                key.startsWith("builtin:") -> {
                    val category = key.removePrefix("builtin:").toBuiltinCategory()
                    if (category != null) {
                        builtinRefs += ConversationBuiltinCategoryCrossRef(
                            row.id,
                            category.name,
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * Round 67 item 14 — the wire builtin name back to the enum:
     * explicit, never `uppercase()` (locale). Unknown strings are
     * null (dropped, never a crash) — the stored form is the enum
     * name, like the hub's own table.
     */
    private fun String.toBuiltinCategory(): MessageCategory? = when (this) {
        "personal" -> MessageCategory.PERSONAL
        "otp" -> MessageCategory.OTP
        "promotional" -> MessageCategory.PROMOTIONAL
        "transactions" -> MessageCategory.TRANSACTIONS
        "other" -> MessageCategory.OTHER
        else -> null
    }

    // -- Shared frame helpers ---------------------------------------

    /**
     * Upserts one conversation frame (`conversations`,
     * `conversation_updated`, `conversation_created`) and records
     * a pinned message that has not arrived yet.
     */
    private suspend fun upsertConversationFrame(
        wire: SyncedConversation,
    ): SyncedConversationResult? {
        val result = mirror.upsertSyncedConversation(wire) ?: return null
        if (wire.unread == 0) {
            notificationRelay.onConversationRead(result.localId)
        }
        val unresolvedPin = result.unresolvedPinnedHubMessageId
        if (unresolvedPin != null) {
            val hubConvId = parseHubId(wire.id)
            if (hubConvId != null) {
                pendingPinned[unresolvedPin] = PendingPin(hubConvId, result.pinnedMessageAt)
            }
        }
        return result
    }

    /**
     * A message just landed: pin it if a conversation was waiting
     * for it, and point at it any replies that quoted it before it
     * arrived.
     */
    private suspend fun resolvePendingFor(hubMessageId: Long, localId: Long) {
        pendingPinned.remove(hubMessageId)?.let { pin ->
            val localConvId = conversationDao.findByHubConversationId(pin.hubConversationId)?.id
            if (localConvId != null) {
                conversationDao.setPinnedMessage(localConvId, localId, pin.pinnedAt)
            }
        }
        pendingQuotes.remove(hubMessageId)?.let { replyIds ->
            for (replyId in replyIds) {
                mirror.resolveReplyTarget(replyId, localId)
            }
        }
    }

    /**
     * Moves one conversation's walk frontier. The frontier only ever
     * moves DOWN (older): the min of the stored value and the new
     * page's oldest id — `"0"` (un-walked) takes the new value.
     * An empty page ([minSyncedId] null) keeps the frontier and
     * only flips the complete flag.
     */
    private suspend fun setFrontier(
        hubConversationId: Long,
        minSyncedId: Long?,
        complete: Boolean,
    ) {
        val existing = stateStore.getConversationState(hubConversationId)
        val current = existing?.minSyncedId?.toLongOrNull() ?: 0L
        val next = when {
            minSyncedId == null -> existing?.minSyncedId ?: "0"
            current == 0L -> minSyncedId
            else -> minOf(current, minSyncedId)
        }
        stateStore.saveConversationState(
            ClientConversationStateEntity(
                hubConversationId = hubConversationId,
                minSyncedId = next.toString(),
                historyComplete = complete,
            ),
        )
    }

    // -- Gap-fill -----------------------------------------------------

    /**
     * Gap-fill: any conversation whose history is incomplete gets a
     * `messages_request` from its stored frontier, until complete.
     * This is the resume path after a dropped connection and the
     * repair path for a single conversation — and what makes a
     * crash mid-full-sync correct: the cursor guards the NEW end,
     * the frontiers guard the OLD end.
     */
    private suspend fun startGapFill() {
        val incomplete = stateStore.listIncompleteConversationIds()
        if (incomplete.isEmpty()) return
        gapFillQueue.clear()
        gapFillQueue.addAll(incomplete)
        gapFillActive = true
        pumpGapFill()
    }

    private suspend fun pumpGapFill() {
        val id = gapFillQueue.firstOrNull()
        if (id == null) {
            gapFillActive = false
            // A resumed run ends when its gap-fill drains: there
            // is no `sync_complete` coming for it (the hub sent
            // the run's long ago, or the parked run never gets
            // one) — completing here persists the cursor, marks
            // the first sync done, and clears the pause record.
            if (resumedRun && ui.value.phase == ClientSyncPhase.Syncing) {
                onSyncComplete()
            }
            return
        }
        val frontier = stateStore.getConversationState(id)?.minSyncedId ?: "0"
        requestPage(id, frontier)
    }

    /**
     * Messaging diagnostics — ask the hub for fresh counts
     * (the thread header pill polls this ~1s while a thread
     * is open; LAN only, zero SMS). A dead session just
     * drops the request — the pill keeps its last-known
     * count and the next poll retries.
     */
    fun requestMessagingDiagnostics() {
        appScope.launch {
            runCatching {
                channel.send(ClientFrames.encodeRequestMessagingDiagnostics())
            }
        }
    }

    private suspend fun requestPage(hubConversationId: Long, beforeId: String) {
        val sent = channel.send(
            ClientFrames.encodeMessagesRequest(hubConversationId.toString(), beforeId, GAP_FILL_LIMIT),
        )
        if (!sent) {
            // Session dropped mid-fill: stop quietly — the reconnect
            // resumes from the stored frontiers.
            gapFillActive = false
            gapFillQueue.clear()
        }
    }

    /**
     * One fetch-on-open page. Unlike [requestPage], a failure here
     * touches only the fetch: the conversation leaves the in-flight
     * set (the next open retries) and gap-fill is left alone — a
     * fetch failure is not a gap-fill failure.
     */
    private suspend fun requestFetchPage(hubConversationId: Long, beforeId: String) {
        val sent = channel.send(
            ClientFrames.encodeMessagesRequest(hubConversationId.toString(), beforeId, GAP_FILL_LIMIT),
        )
        if (!sent) {
            fetchInFlight.remove(hubConversationId)
        }
    }

    private inline fun updateUi(transform: (ClientSyncUiState) -> ClientSyncUiState) {
        _ui.update(transform)
    }

    companion object {
        /**
         * How long a delta (reconnect) sync must run before its
         * progress shows when the phone has not announced any work
         * yet — long enough that a sub-second empty catch-up stays
         * invisible, short enough that a real catch-up never feels
         * stuck. (Desktop `DELTA_SYNC_DIALOG_DELAY_MS`.)
         */
        const val DELTA_SYNC_DIALOG_DELAY_MS = 1_000L

        /** Page size for gap-fill / fetch-on-open (the hub caps at 200). */
        const val GAP_FILL_LIMIT = 200

        /**
         * The stall watchdog: how long an active full sync may go
         * without a `messages_batch` before it pauses
         * (`NO_RESPONSE`). 60 s is comfortably above the 30 s
         * heartbeat and far above a normal inter-batch gap (see
         * `startStallWatchdog`).
         */
        const val STALL_WATCHDOG_TIMEOUT_MS = 60_000L

        /** [ClientSyncUiState.errorCode] when the request never went out (dead session). */
        const val ERROR_NOT_CONNECTED = "not_connected"
    }
}

/**
 * Client mode — the Hilt entry point for [ClientSyncEngine], for
 * callers that cannot take it as a constructor parameter
 * ([ThreadViewModel] is at the constructor-parameter cap).
 * Resolved from the injected application context, the same way
 * `RecentReactionsStore` is reached.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ClientSyncEngineEntryPoint {
    fun clientSyncEngine(): ClientSyncEngine
}
