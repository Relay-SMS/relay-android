/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.sync.calls.CallDialer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Slice 2 — one session's sync engine: request handling, the initial
 * stream, and the live collectors. One engine per WebSocket session,
 * created by [SyncServer] and cancelled when the session ends.
 *
 * The engine never blocks the session's frame loop: [onSyncRequest]
 * and [onMessagesRequest] only start jobs; the stream runs in the
 * engine's own scope. Live push runs from [start] (auth) onwards,
 * concurrently with the initial stream — upserts by id make
 * duplicates harmless, so no mode switch is needed.
 *
 * Slice 3 adds the send + write-back handlers ([onSendMessage] and
 * the action handlers), in the same shape: each runs in its own job
 * on the engine scope, so a slow send never blocks the frame loop,
 * the heartbeat, or an in-progress sync stream. The engine itself
 * holds no send state — the dedup lives in the source (§3 of the
 * Slice 3 design), so a dead session loses nothing.
 *
 * Slice 4 adds the attachment-byte handlers ([onAttachmentRequest],
 * [onUploadStart], [onUploadChunk]) in the same shape. The engine
 * owns the chunking: it reads the download stream in 64 KiB slices
 * on `Dispatchers.IO`, hashes incrementally, and sends the frames —
 * the source only opens the stream. A cancelled job (session end)
 * closes the stream — no leak.
 *
 * Phase 2 adds the scheduled-send handler ([onScheduleMessage]) in
 * the same shape; the runner is file-scope like the Slice 4 ones.
 * The scheduled-cancel handler ([onCancelScheduled]) follows it.
 * Round 71 adds the scheduled listing: the phone sends its pending
 * schedules as `scheduled_messages` after every snapshot
 * ([sendScheduledSnapshot], right after the presence snapshot),
 * and the desktop cancels a phone-created schedule by the phone's
 * row id ([onCancelScheduledById], same shape as the key cancel,
 * answered with `schedule_cancelled` matched by `message_id`).
 *
 * Create conversation adds the new-conversation handler
 * ([onCreateConversation]) in the same shape; the runner is
 * file-scope like the Slice 4 ones.
 *
 * Round 3 adds the contact-photo handler ([onSetContactPhoto]) in
 * the same shape; the runner is file-scope like the Slice 4 ones.
 *
 * Live calls add the dial handler ([onDialRequest]) and the
 * end-call handler ([onEndCallRequest]) in the same shape; the
 * runners live file-scope in SyncEngineCalls.kt (SyncEngine.kt
 * is at the Detekt function limit). The
 * inbound call frames (`incoming_call`, `call_state`) are NOT an
 * engine concern — the server broadcasts them from the shared
 * observer (see [SyncServer]), so every session hears them.
 *
 * Category mutes add the `set_category_muted` handler
 * ([onSetCategoryMuted]) — through [runAction], like the other
 * flag actions, with the category echoed on `action_result` —
 * plus a third live collector ([collectCategoryMutes]) that
 * pushes the full muted set whenever it changes on the phone,
 * and the same full set after every snapshot in [runStream].
 * A new conversation's first message also pushes here now: the
 * new-conversation arm of the conversation diff calls
 * [pushNewMessages], so a first text from a new number notifies
 * on the desktop like any other (the desktop notifies only from
 * `message_new`).
 *
 * Round 57 adds the maps-provider sync: the `set_maps_provider`
 * handler ([onSetMapsProvider]) — through [runAction], like the
 * other flag actions, but WITHOUT an echo (one setting, one
 * in-flight write at most, so there is nothing to attribute) —
 * plus a live collector ([collectMapsProvider]) that pushes the
 * choice + marker whenever either changes on the phone, and the
 * same state after every snapshot in [runStream]. Unlike the
 * mutes this is last-write-wins, not phone-wins-always: the
 * apply rule lives in the source ([SyncMessageSource]).
 *
 * Round 67 item 14 adds the custom-category sync: the
 * `set_conversation_categories` handler
 * ([onSetConversationCategories]) — through [runAction], like
 * the other flag actions, with the conversation id echoed on
 * `action_result` — plus a live collector
 * ([collectCustomCategories]) that pushes the full state
 * whenever anything in it changes on the phone (an applied
 * write-back included), and the same full state after every
 * snapshot in [runStream]. The frame carries the
 * per-conversation EFFECTIVE membership, so the client renders
 * it verbatim and never re-derives the override.
 *
 * Slice 5 adds the contact-sync handlers ([onContactsRequest],
 * [onAvatarRequest]) in the same shape, plus the contact snapshot
 * inside [runStream] (read once before `sync_started`, streamed
 * after it, before the conversations). Contacts failing never fails
 * message sync: a contacts failure rides as `contacts_error` and
 * the stream proceeds. Debug logging here is counts only — contact
 * names and numbers never reach the log.
 *
 * Round 42 adds the E2E safety-number + notice sync: the
 * `set_e2e_verified` / `retry_e2e_probe` handlers
 * ([onSetE2eVerified], [onRetryE2eProbe]) — through [runAction],
 * like the other flag actions, with the address echoed on
 * `action_result` — plus two live collectors
 * ([collectE2eSafetyNumbers], [collectE2eNotices]) that push the
 * full sets whenever they change on the phone, and the same full
 * sets after every snapshot in [runStream]. The E2E sync is gated
 * on the [e2eSource] being present (null in tests): without it,
 * no E2E frame is sent and the commands answer `ok: false`.
 * There is no E2E on/off setting to gate on — E2E itself is
 * always on (lazy identity), and the only encryption setting
 * (auto-discovery) governs outbound probes, not sync. Round 69
 * adds the `send_read_receipt` handler ([onSendReadReceipt]):
 * the desktop's read becomes the phone's 0x07 data SMS, gated
 * by the source — and unlike the other E2E commands it answers
 * NOTHING (a gated frame is dropped silently). Round 70 adds
 * the `send_typing` handler ([onSendTyping]) the same way: the
 * desktop's typing becomes the phone's 0x04 / 0x05 typing
 * packet, gated by the source, answering nothing. Round 71
 * adds the `rename_conversation` handler
 * ([onRenameConversation]) the same way: a linked device's
 * rename becomes the phone's own rename (normalized, applied,
 * and broadcast to the group's Relay members as the 0x0B
 * group-name packet), answering nothing. Round 72 adds the
 * `send_presence` handler ([onSendPresence]) the same way:
 * the tablet's viewing becomes the phone's 0x06 presence
 * packet, gated by the source, answering nothing. Round 73
 * adds the `send_group_read_receipt` handler
 * ([onSendGroupReadReceipt]) the same way: a linked device's
 * group read becomes the phone's 0x08 group frame, gated by the
 * source, answering nothing — and the Encryption-settings sync:
 * the `set_encryption_setting` handler
 * ([onSetEncryptionSetting]) — through [runAction], like the
 * other flag actions, but WITHOUT an echo (one setting, one
 * in-flight write at most, so there is nothing to attribute) —
 * plus a live collector ([collectEncryptionSettings]) that
 * pushes the full toggle set whenever any toggle changes on the
 * phone, and the same full set after every snapshot in
 * [runStream] ([sendEncryptionSettingsSnapshot]). The same
 * round extends [onSendPresence] to groups: the tablet's group
 * viewing becomes the phone's 0x0C group frame, gated by the
 * source, answering nothing.
 * The display-settings sync mirrors the Encryption-settings
 * sync: the `set_display_setting` handler
 * ([onSetDisplaySetting]) — through [runAction], like the
 * other flag actions, but WITHOUT an echo (one setting, one
 * in-flight write at most, so there is nothing to attribute) —
 * plus a live collector ([collectDisplaySettings]) that pushes
 * the full display set whenever any of the three values changes
 * on the phone, and the same full set after every snapshot in
 * [runStream] ([sendDisplaySettingsSnapshot]), right after the
 * Encryption settings and before the custom categories.
 * Round 71 adds the presence snapshot ([sendPresenceSnapshot]):
 * after every snapshot the engine sends the phone's current
 * per-conversation last-seen values as `presence_snapshot`,
 * so a linked device that missed the fire-and-forget `presence`
 * heartbeats while it was away still learns them on connect.
 * The live presence forwarding is untouched — the snapshot is
 * additive, on connect only.
 *
 * Round 72 adds the chat-background sync ([onSetChatBackground],
 * [sendChatBackgroundSnapshot]): a linked device's
 * `set_chat_background` is applied through the source, answered
 * with `action_result`, and forwarded to every authenticated
 * session through [broadcastFrame] (the server's broadcast —
 * the originator hears its own frame back as an echo and
 * re-applies it idempotently); a hub-local pick reaches the
 * sessions the same way, through the forwarder's server
 * broadcast. After every snapshot the engine sends one
 * `set_chat_background` per conversation with a non-default
 * background, so a reconnecting device picks the current
 * backgrounds up.
 *
 * Sticker Round B adds the sticker-pack sync, through
 * [stickerPackEngine] (its own per-session engine, like the
 * note engine): the full pack set after every snapshot and on
 * any phone-side pack change, plus the pack-file request
 * handler. The pack sync is gated on the sticker-pack source
 * being present (null in tests): without it, no pack frame is
 * sent.
 *
 * The engine holds no state beyond the session: cursors live on the
 * desktop. The per-conversation "max sent id" tracking exists only
 * to keep the live path from re-pushing whole threads.
 *
 * Sync pause/resume — the stream holds the [SyncWakelock] while it
 * runs, so a brief screen-off doesn't freeze the sync. The lock is
 * taken when a stream starts and released in a `finally` when it
 * ends, errors, or is cancelled — and only for sync streams: never
 * for attachment downloads/uploads, live push, or anything else.
 * A superseded stream must not release the lock under its
 * replacement (see [onSyncRequest]), so the engine tracks which
 * stream job owns the lock.
 *
 * @param source the message store, behind the [SyncMessageSource] seam.
 * @param parentScope the session's scope; the engine's jobs are
 * children of it, so a dead socket takes the engine with it.
 * @param send carries one outbound text frame to the client.
 * @param wakelock the bounded partial wakelock, held only while a
 * sync stream runs (see [onSyncRequest]).
 * @param callDialer the dial/end executor for `dial_request`
 * and `end_call_request`, or null when the session has none
 * (tests): a dial or an end then answers `failed` instead of
 * crashing.
 * @param noteSource the note store seam, or null when the session
 * has none (tests): the notes phase is skipped and note frames are
 * ignored.
 * @param e2eSource the E2E store seam, or null when the session
 * has none (tests): no E2E frame is sent and the E2E commands
 * answer `ok: false` instead of crashing.
 * @param broadcastFrame the server's broadcast to every
 * authenticated session, or null when the session has none
 * (tests): a successfully applied `set_chat_background` is
 * forwarded through it, so the other linked devices learn the
 * new background without waiting for the next (re)connect.
 * @param stickerPackSource the sticker-pack store seam, or
 * null when the session has none (tests): no `sticker_packs`
 * frame is sent and a pack-file request answers
 * `sticker_pack_file_error` `unknown_sticker_file` instead of
 * crashing. Sticker Round B: the full pack set rides after
 * every snapshot (last, after the chat backgrounds) and on
 * any phone-side pack change, through [stickerPackEngine].
 */
class SyncEngine(
    private val source: SyncMessageSource,
    parentScope: CoroutineScope,
    private val send: suspend (String) -> Unit,
    private val wakelock: SyncWakelock,
    private val callDialer: CallDialer? = null,
    private val noteSource: NoteSyncSource? = null,
    private val e2eSource: E2eSyncSource? = null,
    private val broadcastFrame: (suspend (String) -> Unit)? = null,
    stickerPackSource: StickerPackSyncSource? = null,
    private val directStateSource: DirectStateSyncSource? = null,
) {
    private val engineJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + engineJob)

    /**
     * Round 36 phase 2 — the note engine for this session, or null
     * when the session has no note source. Public so the session
     * handler can dispatch note frames through it.
     */
    val noteEngine: NoteSyncEngine? =
        noteSource?.let { NoteSyncEngine(it, parentScope, send) }

    /**
     * Sticker Round B — the sticker-pack engine for this
     * session, or null when the session has no pack source.
     * Public so the session handler can dispatch pack-file
     * requests through it.
     */
    val stickerPackEngine: StickerPackSyncEngine? =
        stickerPackSource?.let { StickerPackSyncEngine(it, parentScope, send) }

    private var streamJob: Job? = null

    private var started = false

    /**
     * Vault conversation sync — whether this session declared
     * `supports_vault_conversations` on its latest
     * `sync_request`. Starts `false` (the live collectors
     * start at auth, before any declaration, and must never
     * push Vault content to an undeclared client) and is
     * re-read from every `sync_request`. Public so the
     * server's broadcast filter can withhold Vault frames
     * from non-declaring sessions.
     */
    @Volatile
    var supportsVaultConversations: Boolean = false
        private set

    /**
     * Vault conversation ids from the latest full
     * conversation list the collector saw — the synchronous
     * gate for the flow-shaped paths (message states, live
     * pushes, category assignments) that cannot suspend to
     * ask the source. Refreshed on every list emission and
     * every snapshot read.
     */
    @Volatile
    private var vaultConversationIds: Set<Long> = emptySet()

    /** The conversations this session may see: Vault rows only when it declared support. */
    private fun visibleConversations(
        list: List<SyncedConversation>,
    ): List<SyncedConversation> =
        if (supportsVaultConversations) list else list.filter { !it.inVault }

    /** Records the Vault ids in [list] for the synchronous gates. */
    private fun noteVaultIds(list: List<SyncedConversation>) {
        vaultConversationIds = list.filter { it.inVault }
            .mapNotNull { it.id.toLongOrNull() }
            .toSet()
    }

    /**
     * True when [conversationId] is a Vault conversation
     * this session may not address (it did not declare
     * support). Asked of the source, so a frame naming a
     * Vault id the collector has not seen yet is still
     * refused; a read failure fails CLOSED for a
     * non-declaring session (refusing is the safe answer).
     */
    private suspend fun vaultBlocked(conversationId: Long): Boolean {
        if (supportsVaultConversations) return false
        return runCatching { source.isVaultConversation(conversationId) }
            .getOrDefault(true)
    }

    /** [vaultBlocked] for a message-addressed frame. */
    private suspend fun vaultBlockedMessage(messageId: Long): Boolean {
        if (supportsVaultConversations) return false
        val conversationId = runCatching {
            source.conversationIdForMessage(messageId)
        }.getOrNull() ?: return false
        return vaultBlocked(conversationId)
    }

    /**
     * Vault conversation sync — the custom-category state as
     * this session may see it. A non-declaring session gets
     * no Vault conversation id anywhere in the frame: not in
     * assignments, not in a category's excluded list, not in
     * a managed category's included/excluded lists. Asked of
     * the source per candidate id (fail-closed via
     * [vaultBlocked]) rather than trusting the collector
     * cache, whose refresh can race a move into the Vault.
     */
    private suspend fun visibleCustomCategories(
        state: SyncProtocol.CustomCategories,
    ): SyncProtocol.CustomCategories {
        if (supportsVaultConversations) return state
        val candidates = buildSet {
            state.assignments.forEach { add(it.conversationId) }
            state.categories.forEach { addAll(it.excludedConversationIds) }
            state.builtins.forEach {
                addAll(it.includedConversationIds)
                addAll(it.excludedConversationIds)
            }
        }
        val hidden = candidates.filter { raw ->
            raw.toLongOrNull()?.let { vaultBlocked(it) } ?: false
        }.toSet()
        if (hidden.isEmpty()) return state
        return state.copy(
            categories = state.categories.map {
                it.copy(excludedConversationIds = it.excludedConversationIds - hidden)
            },
            assignments = state.assignments.filter { it.conversationId !in hidden },
            builtins = state.builtins.map {
                it.copy(
                    includedConversationIds = it.includedConversationIds - hidden,
                    excludedConversationIds = it.excludedConversationIds - hidden,
                )
            },
        )
    }

    /** Last conversation snapshot the live collector saw (by id). */
    private var lastConversations: Map<String, SyncedConversation> = emptyMap()

    /**
     * Direct-state sync — the last `direct_state` frame this
     * session sent per hub conversation id. The collector
     * diffs against it (only changed peers cross the link)
     * and answers a peer that leaves the set with a
     * `direct_enabled: false` tombstone built from it.
     * Guarded by [directStateMutex]: the snapshot (stream
     * job) and the collector (its own job) both write it.
     */
    private val lastDirectStates =
        mutableMapOf<String, SyncProtocol.DirectState>()
    private val directStateMutex = Mutex()

    /** Per-conversation max message id pushed this session (live path). */
    private val maxSentByConversation = ConcurrentHashMap<Long, Long>()

    /**
     * Baseline max id at collector start — live push only covers
     * newer messages. Null until the read succeeds: a failed read
     * must NEVER default to 0, or the first conversation diff
     * would re-push every old message as `message_new` and flood
     * the linked device with notifications for history.
     */
    @Volatile
    private var liveBaselineId: Long? = null

    /** Ids of the most recent messages pushed this session (states watch). */
    private val watchedIds = MutableStateFlow<List<Long>>(emptyList())

    /** Last states the watch saw, by message id. */
    private var lastStates: Map<Long, MessageState> = emptyMap()

    /**
     * The state each message carried in the frame that first
     * pushed it this session (`message_new` / `messages_batch`),
     * by message id — the baseline a newly-watched id's first
     * sighting is compared against (see [collectMessageStates]).
     * An entry is consumed at that first sighting and pruned
     * when its id slides out of the watch (see [notePushed]),
     * so the map stays bounded by the watch. Written by the
     * push paths, read by the states collector — concurrent.
     */
    private val pushedStates = ConcurrentHashMap<Long, MessageState>()

    /**
     * Starts the live collectors. Called once, when the session
     * authenticates. Idempotent — a second call is a no-op.
     */
    fun start() {
        if (started) return
        started = true
        scope.launch { collectConversations() }
        scope.launch { collectMessageStates() }
        scope.launch { collectCategoryMutes() }
        scope.launch { collectMapsProvider() }
        scope.launch { collectCustomCategories() }
        scope.launch { collectCustomFilters() }
        scope.launch { collectE2eSafetyNumbers() }
        scope.launch { collectE2eNotices() }
        scope.launch { collectEncryptionSettings() }
        scope.launch { collectDisplaySettings() }
        scope.launch { collectVaultPin() }
        scope.launch { com.relay.sms.licensing.LicenseSync.collect(send) }
        scope.launch { collectOwnProfile() }
        scope.launch { collectPeerProfiles() }
        scope.launch { collectDirectStates() }
        scope.launch { collectMediaKeyArrivals() }
        noteEngine?.start()
        stickerPackEngine?.start()
    }

    /**
     * Handles a `sync_request`: cancels any stream in progress and
     * starts a fresh one. Returns immediately — the stream runs in
     * the engine's scope, never on the frame loop. A failure mid-stream
     * answers `sync_error` (generic message, never a stack trace);
     * the socket stays up.
     *
     * The stream holds the [wakelock] from start to finish — taken
     * when the stream job starts, released in the `finally` when it
     * ends, errors, or is cancelled — so a brief screen-off doesn't
     * freeze the sync. The holder is reference-counted, so a
     * superseded stream's `finally` only drops its own count and
     * can never release the lock under its replacement, in either
     * interleaving.
     */
    fun onSyncRequest(request: SyncProtocol.SyncRequest) {
        // Vault conversation sync — the declaration is read
        // before the stream starts, so the snapshot and the
        // live diff agree on this session's visible set.
        supportsVaultConversations = request.supportsVaultConversations
        streamJob?.cancel()
        streamJob = scope.launch {
            wakelock.acquire()
            try {
                runStream(request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: sync stream failed")
                runCatching { send(syncErrorInternal()) }
            } finally {
                wakelock.release()
            }
        }
    }

    /** Handles a `messages_request`: one page fetch, answered with one `messages_batch`. */
    fun onMessagesRequest(request: SyncProtocol.MessagesRequest) {
        scope.launch {
            try {
                runMessagesRequest(request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: messages request failed")
                runCatching { send(syncErrorInternal()) }
            }
        }
    }

    // -- Slice 3: send + write-back -----------------------------------
    // Same shape as the read handlers: each starts a job and returns
    // immediately, so a slow send never blocks the frame loop.

    /** Handles a `send_message`: answered with `message_sent` or `message_failed`. */
    fun onSendMessage(request: SyncProtocol.SendMessage) {
        scope.launch {
            try {
                runSendMessage(request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: send failed")
                runCatching { send(sendFailedInternal(request)) }
            }
        }
    }

    /** Handles a `mark_read`, answered with `action_result`. */
    fun onMarkRead(request: SyncProtocol.MarkRead) {
        scope.launch {
            runAction("mark_read", request.conversationId, null) { source.markRead(it) }
        }
    }

    /** Handles a `mark_unread`, answered with `action_result`. */
    fun onMarkUnread(request: SyncProtocol.MarkUnread) {
        scope.launch {
            runAction("mark_unread", request.conversationId, null) { source.markUnread(it) }
        }
    }

    /** Handles a `mark_all_read`, answered with `action_result`. */
    fun onMarkAllRead() {
        scope.launch {
            runAction("mark_all_read", null, null) { source.markAllRead() }
        }
    }

    /** Handles a `set_pin`, answered with `action_result`. */
    fun onSetPin(request: SyncProtocol.SetPin) {
        scope.launch {
            runAction("set_pin", request.conversationId, null) { source.setPinned(it, request.value) }
        }
    }

    /** Handles a `set_archived`, answered with `action_result`. */
    fun onSetArchived(request: SyncProtocol.SetArchived) {
        scope.launch {
            runAction("set_archived", request.conversationId, null) { source.setArchived(it, request.value) }
        }
    }

    /** Handles a `set_muted`, answered with `action_result`. */
    fun onSetMuted(request: SyncProtocol.SetMuted) {
        scope.launch {
            runAction("set_muted", request.conversationId, null) { source.setMuted(it, request.value) }
        }
    }

    /**
     * Handles a `set_disappearing_timer`, answered with
     * `action_result` like `set_muted` (the conversation id
     * echoed, so the sender attributes a refusal to the thread
     * it picked in and toasts the message). The source runs
     * the phone UI's own path; the applied timer rides back
     * to every session on the `conversation_updated` the row
     * change emits — that push, not the ack, is what carries
     * the new timer to the other linked devices.
     */
    fun onSetDisappearingTimer(request: SyncProtocol.SetDisappearingTimer) {
        scope.launch {
            runAction("set_disappearing_timer", request.conversationId, null) {
                source.setDisappearingTimer(it, request.timerMs)
            }
        }
    }

    /** Handles a `set_category_muted`, answered with `action_result` (the category echoed). */
    fun onSetCategoryMuted(request: SyncProtocol.SetCategoryMuted) {
        scope.launch {
            runAction("set_category_muted", null, null, request.category) {
                source.setCategoryMuted(request.category, request.muted)
            }
        }
    }

    /**
     * Handles a `set_conversation_categories`, answered with
     * `action_result` (the conversation id echoed, so the sender
     * attributes the reply to the conversation it changed and
     * reverts its optimistic set on refusal). The source
     * validates the whole set before applying anything; a
     * successful apply rides back to every session on the
     * `custom_categories` collector's full-state broadcast —
     * that push, not the ack, is what carries the new assignment
     * to the other linked devices.
     */
    fun onSetConversationCategories(request: SyncProtocol.SetConversationCategories) {
        scope.launch {
            runAction("set_conversation_categories", request.conversationId, null) {
                source.setConversationCategories(it, request.categories)
            }
        }
    }

    /**
     * Relay Pro — handles a `set_custom_filter_rules`, answered
     * with `action_result` (no echo: one rule set, one in-flight
     * write at most). The source validates the whole set and
     * the Pro rule before applying anything; a successful apply
     * rides back to every session on the `custom_categories`
     * collector's broadcast (with `filter_rules`) — that push
     * is the confirmation every linked device converges on.
     */
    fun onSetCustomFilterRules(request: SyncProtocol.SetCustomFilterRules) {
        scope.launch {
            runAction("set_custom_filter_rules", null, null) {
                source.setCustomFilterRules(request.filterRules)
            }
            // The authoritative canonical snapshot follows either
            // way, so a desktop hearing about the legacy write
            // converges too.
            runCatching {
                send(SyncProtocol.encodeCustomFilters(source.customFilters()))
            }
        }
    }

    /**
     * Relay Pro — handles a `set_custom_filters` (the desktop
     * contract), answered with `action_result` and then the
     * authoritative `custom_filters` snapshot — on success as
     * the acknowledgement, on refusal (e.g. not Pro on the
     * phone) so the sender converges on the hub's set instead
     * of keeping rules the hub never stored. Every other
     * session learns the change from the collectors' broadcasts.
     */
    fun onSetCustomFilters(request: SyncProtocol.SetCustomFilters) {
        scope.launch {
            runAction("set_custom_filters", null, null) {
                source.setCustomFilters(request.rules)
            }
            runCatching {
                send(SyncProtocol.encodeCustomFilters(source.customFilters()))
            }
        }
    }

    /**
     * Categories overhaul — handles a `set_custom_categories`
     * (the desktop/tablet management contract), answered with
     * `action_result` and then the authoritative
     * `custom_categories` snapshot — on success as the
     * acknowledgement (carrying any hub ids minted for
     * client-created categories), on refusal so the sender
     * converges on the hub's set. Every other session learns
     * the change from the categories collector's broadcast.
     */
    fun onSetCustomCategories(request: SyncProtocol.SetCustomCategories) {
        scope.launch {
            runAction("set_custom_categories", null, null) {
                source.setCustomCategories(request.categories)
            }
            runCatching {
                send(SyncProtocol.encodeCustomCategories(visibleCustomCategories(source.customCategories())))
            }
        }
    }

    /**
     * Round 57 — handles a `set_maps_provider`, answered with
     * `action_result` (no echo: one setting, one in-flight write
     * at most). The source applies it only when the marker is
     * strictly newer than the phone's stored one; a stale marker
     * answers `ok: false` code `stale`, and the desktop reverts
     * to the last phone-confirmed value.
     */
    fun onSetMapsProvider(request: SyncProtocol.SetMapsProvider) {
        scope.launch {
            runAction("set_maps_provider", null, null) {
                source.setMapsProvider(request.provider, request.updatedAt)
            }
        }
    }

    /**
     * Round 62 — handles a `set_chat_color`, answered with
     * `action_result`. The applied color rides back to every
     * session on the `conversation_updated` the row change emits —
     * that push, not the ack, is what carries the color to the
     * other linked devices. Round 71 item 14 — the frame's
     * `gradient` rides along (the hub applies colour and gradient
     * together, and the same `conversation_updated` carries both
     * back).
     */
    fun onSetChatColor(request: SyncProtocol.SetChatColor) {
        scope.launch {
            runAction("set_chat_color", request.conversationId, null) {
                source.setChatColor(it, request.color, request.gradient)
            }
        }
    }

    /**
     * Round 72 — handles a `set_chat_background`, answered with
     * `action_result` (`ok: true` on success, `ok: false` with a
     * code on refusal — the conversation id is echoed either way,
     * so the sender attributes the reply to one pick and reverts
     * its optimistic change on refusal). A successfully applied
     * background is then forwarded to every authenticated session
     * through [broadcastFrame] — that push, not the ack, is what
     * carries the background to the other linked devices (the
     * originator hears its own frame back as an echo and
     * re-applies it idempotently). Same shape as the other
     * handlers: starts a job and returns immediately, so a slow
     * image write never blocks the frame loop.
     */
    fun onSetChatBackground(request: SyncProtocol.SetChatBackground) {
        scope.launch {
            try {
                runSetChatBackground(source, send, broadcastFrame, request, supportsVaultConversations)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: set chat background failed")
                runCatching { send(setChatBackgroundFailedInternal(request.conversationId)) }
            }
        }
    }

    /** Handles a `set_blocked`, answered with `action_result`. */
    fun onSetBlocked(request: SyncProtocol.SetBlocked) {
        scope.launch {
            runAction("set_blocked", request.conversationId, null) { source.setBlocked(it, request.value) }
        }
    }

    fun onLeaveGroup(request: SyncProtocol.LeaveGroup) {
        scope.launch {
            runAction("leave_group", request.conversationId, null) { source.leaveGroup(it) }
        }
    }

    fun onLeavePlainGroup(request: SyncProtocol.LeavePlainGroup) {
        scope.launch {
            runAction("leave_plain_group", request.conversationId, null) {
                source.leavePlainGroup(it)
            }
        }
    }

    /** Handles a `set_vault`, answered with `action_result`. */
    fun onSetVault(request: SyncProtocol.SetVault) {
        scope.launch {
            runAction("set_vault", request.conversationId, null) {
                source.setVault(it, request.value)
            }
        }
    }

    /** Handles a `set_reaction`, answered with `action_result`. */
    fun onSetReaction(request: SyncProtocol.SetReaction) {
        scope.launch {
            runAction("set_reaction", request.conversationId, request.messageId) { conversationId ->
                val messageId = request.messageId.toLongOrNull()
                    ?: return@runAction ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                        message = "Message not found.",
                    )
                source.setReaction(conversationId, messageId, request.emoji)
            }
        }
    }

    /** Handles a `set_pinned_message`, answered with `action_result`. */
    fun onSetPinnedMessage(request: SyncProtocol.SetPinnedMessage) {
        scope.launch {
            runAction("set_pinned_message", request.conversationId, request.messageId) { conversationId ->
                val messageId = request.messageId?.toLongOrNull()
                if (request.messageId != null && messageId == null) {
                    return@runAction ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                        message = "Message not found.",
                    )
                }
                source.setPinnedMessage(conversationId, messageId)
            }
        }
    }

    /**
     * Handles an `edit_message` / `delete_message` (E2E
     * edit/delete): the hub validates and applies it, answers
     * `action_result`, and broadcasts the resulting
     * `message_updated` / `message_deleted` to every session —
     * the originator included, so it reconciles from the same
     * frame as every other linked device.
     */
    fun onMessageCommand(command: SyncProtocol.Parsed.MessageCommand) {
        scope.launch {
            when (command) {
                is SyncProtocol.Parsed.EditMessage -> runMessageMutation(
                    send,
                    broadcastFrame,
                    "edit_message",
                    command.value.messageId,
                ) { messageId ->
                    if (vaultBlockedMessage(messageId)) {
                        vaultMutationRefusal("This message couldn't be edited.")
                    } else {
                        source.editMessage(messageId, command.value.body)
                    }
                }

                is SyncProtocol.Parsed.DeleteMessage -> runMessageMutation(
                    send,
                    broadcastFrame,
                    "delete_message",
                    command.value.messageId,
                ) { messageId ->
                    if (vaultBlockedMessage(messageId)) {
                        vaultMutationRefusal("This message couldn't be deleted.")
                    } else {
                        source.deleteMessage(messageId, command.value.scope)
                    }
                }

                is SyncProtocol.Parsed.DeleteMessages -> runMessageMutation(
                    send,
                    broadcastFrame,
                    "delete_messages",
                    command.value.messageIds.firstOrNull().orEmpty(),
                ) {
                    val ids = command.value.messageIds.mapNotNull { it.toLongOrNull() }
                    if (ids.any { vaultBlockedMessage(it) }) {
                        vaultMutationRefusal("This message couldn't be deleted.")
                    } else {
                        source.deleteMessages(ids, command.value.scope)
                    }
                }

                is SyncProtocol.Parsed.ChunkRecoveryRequest -> runAction(
                    "chunk_recovery_request",
                    command.value.conversationId,
                    null,
                ) { conversationId ->
                    source.requestChunkRecovery(
                        conversationId,
                        command.value.transferId,
                    )
                }

                is SyncProtocol.Parsed.ChunkedTransferCancel -> runAction(
                    "chunked_transfer_cancel",
                    command.value.conversationId,
                    command.value.transferId,
                ) { conversationId ->
                    source.cancelChunkedTransfer(
                        conversationId,
                        command.value.transferId,
                        command.value.direction,
                    )
                }
            }
        }
    }

    // -- Slice 4: attachment bytes --------------------------------------
    // Same shape as the other handlers: each starts a job and returns
    // immediately, so a slow download never blocks the frame loop.

    /**
     * Handles an `attachment_request`: streams the bytes in 64 KiB
     * chunks, or answers `attachment_error`. Downloads run
     * concurrently (one job each); chunks for different attachments
     * interleave on the wire, each tagged with its `attachment_id`.
     */
    fun onAttachmentRequest(request: SyncProtocol.AttachmentRequest) {
        scope.launch {
            try {
                // Round 36 phase 2 — a note download carries the
                // `"note:"` prefix on BOTH ids; the note engine
                // streams it (no note engine = no note source, so
                // the id is unknown — same answer as a missing file).
                if (request.attachmentId.startsWith(SyncProtocol.NOTE_ATTACHMENT_ID_PREFIX)) {
                    val engine = noteEngine
                    if (engine == null) {
                        send(
                            attachmentError(
                                request.attachmentId,
                                SyncProtocol.AttachmentError.UNKNOWN_ATTACHMENT,
                                "This attachment couldn't be found.",
                            ),
                        )
                    } else {
                        engine.runNoteAttachmentRequest(request)
                    }
                    return@launch
                }
                runAttachmentRequest(source, send, request, supportsVaultConversations)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: attachment request failed")
                runCatching { send(attachmentErrorInternal(request.attachmentId)) }
            }
        }
    }

    /** Handles an `attachment_upload_start`, answered with `attachment_upload_ready` or `attachment_upload_error`. */
    fun onUploadStart(request: SyncProtocol.AttachmentUploadStart) {
        scope.launch {
            try {
                runUploadStart(source, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: upload start failed")
                runCatching {
                    // Val-extracted (was a nested `send(uploadError(...))`): keeps
                    // the class under the LargeClass limit after the wrapping fixes.
                    val errorFrame = uploadError(
                        request.clientMessageId,
                        request.index,
                        SyncProtocol.AttachmentUploadError.INTERNAL,
                        "This file couldn't be uploaded.",
                    )
                    send(errorFrame)
                }
            }
        }
    }

    /**
     * Handles an `attachment_upload_chunk`: answered with
     * `attachment_upload_done` on the final chunk, or
     * `attachment_upload_error`. Non-final chunks get no ack — TCP is
     * the flow control.
     */
    fun onUploadChunk(request: SyncProtocol.AttachmentUploadChunk) {
        scope.launch {
            try {
                runUploadChunk(source, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: upload chunk failed")
                runCatching {
                    // Val-extracted (was a nested `send(uploadError(...))`): keeps
                    // the class under the LargeClass limit after the wrapping fixes.
                    val errorFrame = uploadError(
                        request.clientMessageId,
                        request.index,
                        SyncProtocol.AttachmentUploadError.INTERNAL,
                        "This file couldn't be uploaded.",
                    )
                    send(errorFrame)
                }
            }
        }
    }

    // -- Phase 2: scheduled sends --------------------------------------
    // Same shape as the other handlers: starts a job and returns
    // immediately, so a slow schedule never blocks the frame loop.

    /** Handles a `schedule_message`: answered with `message_scheduled` or `message_failed`. */
    fun onScheduleMessage(request: SyncProtocol.ScheduleMessage) {
        scope.launch {
            try {
                runScheduleMessage(source, send, request, supportsVaultConversations)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: schedule failed")
                runCatching { send(scheduleFailedInternal(request)) }
            }
        }
    }

    /** Handles a `cancel_scheduled`: answered with `schedule_cancelled` or `message_failed`. */
    fun onCancelScheduled(request: SyncProtocol.CancelScheduled) {
        scope.launch {
            try {
                runCancelScheduled(source, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: cancel scheduled failed")
                runCatching { send(cancelFailedInternal(request)) }
            }
        }
    }

    /** Handles a `cancel_scheduled_by_id`: answered with `schedule_cancelled` or `message_failed`. */
    fun onCancelScheduledById(request: SyncProtocol.CancelScheduledById) {
        scope.launch {
            try {
                runCancelScheduledById(source, send, request, supportsVaultConversations)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: cancel scheduled by id failed")
                runCatching { send(cancelByIdFailedInternal(request)) }
            }
        }
    }

    // -- Create conversation -------------------------------------------
    // Same shape as the other handlers: starts a job and returns
    // immediately, so a slow create never blocks the frame loop.

    /**
     * Handles a `create_conversation`: answered with
     * `conversation_created` or `action_result` (`ok: false` — no
     * `conversation_id`, none exists yet).
     */
    fun onCreateConversation(request: SyncProtocol.CreateConversation) {
        scope.launch {
            try {
                runCreateConversation(source, send, request, supportsVaultConversations)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: create conversation failed")
                runCatching { send(createFailedInternal()) }
            }
        }
    }

    // -- Slice 5: contact sync -----------------------------------------
    // Same shape as the other handlers: each starts a job and returns
    // immediately, so a slow contacts read never blocks the frame loop.

    /**
     * Handles a `contacts_request`: re-streams the full snapshot, or
     * answers `contacts_error`. Never touches messages.
     */
    fun onContactsRequest() {
        scope.launch {
            try {
                runContactsRequest(source, send)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: contacts request failed")
                runCatching { send(contactsErrorInternal()) }
            }
        }
    }

    /**
     * Handles an `avatar_request`: streams the photo through the
     * Slice 4 chunk sender under the `avatar:<number>` id, or
     * answers `attachment_error`.
     */
    fun onAvatarRequest(request: SyncProtocol.AvatarRequest) {
        scope.launch {
            try {
                runAvatarRequest(source, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: avatar request failed")
                runCatching { send(attachmentErrorInternal(avatarId(request.address))) }
            }
        }
    }

    // -- Round 3: contact photo ----------------------------------------
    // Same shape as the other handlers: starts a job and returns
    // immediately, so a slow photo write never blocks the frame loop.

    /**
     * Handles a `set_contact_photo`: answered with `action_result`
     * (`ok: true` on success, `ok: false` with a code on refusal —
     * the address is echoed either way, so the desktop attributes
     * the reply to one pick).
     */
    fun onSetContactPhoto(request: SyncProtocol.SetContactPhoto) {
        scope.launch {
            try {
                runSetContactPhoto(source, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: set contact photo failed")
                runCatching { send(setContactPhotoFailedInternal(request.address)) }
            }
        }
    }

    // -- Live calls: dial + end call -----------------------------------
    // Same shape as the other handlers: starts a job and returns
    // immediately, so a slow dial never blocks the frame loop.

    /**
     * Handles a `dial_request`: answered with `dial_result`
     * (`ok: true` when the call was placed, `ok: false` with a
     * snake_case code on refusal — see [SyncProtocol.DialResult]).
     */
    fun onDialRequest(request: SyncProtocol.DialRequest) {
        scope.launch {
            try {
                runDialRequest(callDialer, send, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: dial request failed")
                runCatching { send(dialResultInternal()) }
            }
        }
    }

    /**
     * Handles an `end_call_request`: answered with
     * `end_call_result` (`ok: true` when a call was ended,
     * `ok: false` with a snake_case code on refusal — see
     * [SyncProtocol.EndCallResult]).
     */
    fun onEndCallRequest() {
        scope.launch {
            try {
                runEndCallRequest(callDialer, send)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: end call request failed")
                runCatching { send(endCallResultInternal()) }
            }
        }
    }

    // -- Round 42: E2E safety numbers + notices ------------------------
    // Same shape as the other handlers: starts a job and returns
    // immediately, so a slow write never blocks the frame loop.
    // Answered with `action_result` (the address echoed); the
    // collector's re-send of the full set is the confirmation.

    /** Handles a `set_e2e_verified`, answered with `action_result`. */
    fun onSetE2eVerified(request: SyncProtocol.SetE2eVerified) {
        scope.launch {
            runAction("set_e2e_verified", null, null, address = request.address) {
                e2eSource?.setVerified(request.address, request.verified)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Encryption sync isn't available on this phone.",
                    )
            }
        }
    }

    /** Handles a `retry_e2e_probe`, answered with `action_result`. */
    fun onRetryE2eProbe(request: SyncProtocol.RetryE2eProbe) {
        scope.launch {
            runAction("retry_e2e_probe", null, null, address = request.address) {
                e2eSource?.retryProbe(request.address, request.method)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Encryption sync isn't available on this phone.",
                    )
            }
        }
    }

    /**
     * Direct-state sync — handles a `direct_retry`, answered
     * with `action_result` (action `direct_retry`, the
     * conversation id and address echoed by [runAction], which
     * also applies the Vault gate). The source runs the hub's
     * manual retry path; the resulting state follows as
     * `direct_state` frames from the collector.
     */
    fun onDirectRetry(request: SyncProtocol.DirectRetry) {
        scope.launch {
            runAction(
                "direct_retry",
                request.conversationId,
                null,
                address = request.address,
            ) { conversationId ->
                directStateSource?.retryDirect(conversationId, request.address)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Direct connection isn't available on this phone.",
                    )
            }
        }
    }

    /**
     * Round 69 — handles a `send_read_receipt`: answered with
     * NOTHING, either way. The desktop sends this fire-and-forget
     * when it marks a 1:1 encrypted thread read, and the phone
     * gates it (its own read-receipts toggle, 1:1 only, live E2E
     * session — see [E2eSyncSource.sendReadReceipt]) and sends
     * the 0x07 data SMS; a gated frame is dropped silently, and
     * a sent receipt needs no ack. A non-numeric conversation id
     * is dropped the same way (the frame is unusable, not a
     * protocol violation — the socket stays up). A session
     * without an E2E source drops it too. Same shape as the other
     * handlers otherwise: starts a job and returns immediately,
     * so a slow send never blocks the frame loop.
     */
    fun onSendReadReceipt(request: SyncProtocol.SendReadReceipt) {
        scope.launch {
            val conversationId = request.conversationId.toLongOrNull() ?: return@launch
            if (!vaultBlocked(conversationId)) {
                runCatching { e2eSource?.sendReadReceipt(conversationId, request.readUpToMs) }
            }
        }
    }

    /**
     * Round 73 — handles a `send_group_read_receipt`: answered
     * with NOTHING, either way. A linked device sends this
     * fire-and-forget when it marks a group encrypted thread
     * read, and the phone gates it (its own read-receipts
     * toggle, group only, live E2E session — see [E2eSyncSource
     * .sendGroupReadReceipt]) and sends the 0x08 group frame; a
     * gated frame is dropped silently, and a sent receipt needs
     * no ack. A non-numeric conversation id is dropped the same
     * way (the frame is unusable, not a protocol violation —
     * the socket stays up). A session without an E2E source
     * drops it too. Same shape as [onSendReadReceipt]: starts a
     * job and returns immediately, so a slow send never blocks
     * the frame loop.
     */
    fun onSendGroupReadReceipt(request: SyncProtocol.SendGroupReadReceipt) {
        scope.launch {
            val conversationId = request.conversationId.toLongOrNull() ?: return@launch
            if (!vaultBlocked(conversationId)) {
                runCatching { e2eSource?.sendGroupReadReceipt(conversationId, request.readUpToMs) }
            }
        }
    }

    /**
     * Round 70 — handles a `send_typing`: answered with NOTHING,
     * either way. The desktop sends this fire-and-forget when
     * its user types (START once, STOP on stop / send / leave /
     * clear — the desktop debounces, the phone just forwards),
     * and the phone gates it (its own typing-indicators toggle,
     * live E2E session — see [E2eSyncSource.sendTyping]) and
     * sends the 0x04 data SMS (1:1) or the 0x05 group frame; a
     * gated frame is dropped silently, and a sent typing packet
     * needs no ack. A non-numeric conversation id is dropped the
     * same way (the frame is unusable, not a protocol violation
     * — the socket stays up). A session without an E2E source
     * drops it too. Same shape as [onSendReadReceipt]: starts a
     * job and returns immediately, so a slow send never blocks
     * the frame loop.
     */
    fun onSendTyping(request: SyncProtocol.SendTyping) {
        scope.launch {
            val conversationId = request.conversationId.toLongOrNull() ?: return@launch
            if (!vaultBlocked(conversationId)) {
                runCatching { e2eSource?.sendTyping(conversationId, request.typing) }
            }
        }
    }

    /**
     * Round 72 — handles a `send_presence`: answered with
     * NOTHING, either way. The tablet sends this fire-and-forget
     * when its user views a thread (VIEWING once, heartbeat
     * every 20 s, STOP on leave — the tablet debounces, the
     * phone just forwards), and the phone gates it (its own
     * presence-indicators toggle, live E2E session — see
     * [E2eSyncSource.sendPresence]) and sends the 0x06 data SMS
     * (1:1) or the 0x0C group frame (round 73 — groups ride this
     * frame too now, the round-72 "1:1 only" gate is gone); a
     * gated frame is dropped silently, and a sent presence packet
     * needs no ack. A non-numeric conversation id is dropped the
     * same way (the frame is unusable, not a protocol violation
     * — the socket stays up). A session without an E2E source
     * drops it too. Same shape as [onSendTyping]: starts a job
     * and returns immediately, so a slow send never blocks the
     * frame loop.
     */
    fun onSendPresence(request: SyncProtocol.SendPresence) {
        scope.launch {
            val conversationId = request.conversationId.toLongOrNull() ?: return@launch
            val state = com.relay.sms.e2e.PresenceState.fromWireName(request.state)
                ?: com.relay.sms.e2e.PresenceState.fromViewing(request.viewing)
            val signal = com.relay.sms.e2e.PresenceSignal(
                state = state,
                readUpToMs = (request.readUpTo ?: 0L).coerceAtLeast(0L),
                e2eMessageId = request.e2eMessageId,
            )
            if (!vaultBlocked(conversationId)) {
                runCatching { e2eSource?.sendPresence(conversationId, signal) }
            }
        }
    }

    /**
     * Round 71 — handles a `rename_conversation`: answered with
     * NOTHING, either way. A linked device sends this
     * fire-and-forget when its user renames a group, and the
     * phone applies it through the same rename as its own
     * ([E2eSyncSource.renameGroup] — normalized, stored, and
     * broadcast to the group's Relay members as the 0x0B
     * group-name packet); a gated frame is dropped silently,
     * and an applied rename needs no ack — the renaming device
     * learns the normalized name back through the usual
     * `conversation_updated` push. A non-numeric conversation
     * id is dropped the same way (the frame is unusable, not a
     * protocol violation — the socket stays up). A session
     * without an E2E source drops it too. Same shape as
     * [onSendTyping]: starts a job and returns immediately, so
     * a slow send never blocks the frame loop.
     */
    fun onRenameConversation(request: SyncProtocol.RenameConversation) {
        scope.launch {
            val conversationId = request.conversationId.toLongOrNull() ?: return@launch
            if (!vaultBlocked(conversationId)) {
                runCatching { e2eSource?.renameGroup(conversationId, request.customName) }
            }
        }
    }

    /**
     * Round 73 — handles a `set_encryption_setting`, answered
     * with `action_result` (no echo: one setting, one in-flight
     * write at most — like [onSetMapsProvider]). A linked device
     * sets one Encryption toggle on the phone; the collector's
     * re-send of the full `encryption_settings` frame is what
     * carries the new value to the other linked devices. An
     * unknown setting key answers `ok: false` with code
     * `unknown_setting` (see [E2eSyncSource.setEncryptionSetting]).
     * A session without an E2E source answers `ok: false` with
     * code `internal` instead of crashing. Same shape as the
     * other handlers otherwise: starts a job and returns
     * immediately, so a slow settings write never blocks the
     * frame loop.
     */
    fun onSetEncryptionSetting(request: SyncProtocol.SetEncryptionSetting) {
        scope.launch {
            runAction("set_encryption_setting", null, null) {
                e2eSource?.setEncryptionSetting(request.setting, request.value)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Encryption sync isn't available on this phone.",
                    )
            }
        }
    }

    /**
     * Display-settings sync — handles a `set_display_setting`,
     * answered with `action_result` (no echo: one setting, one
     * in-flight write at most — like [onSetEncryptionSetting]).
     * A linked device sets one display value on the phone; the
     * collector's re-send of the full `display_settings` frame
     * is what carries the new value to the other linked devices.
     * An unknown setting key answers `ok: false` with code
     * `unknown_setting` (see [E2eSyncSource.setDisplaySetting]).
     * A session without an E2E source answers `ok: false` with
     * code `internal` instead of crashing. Same shape as the
     * other handlers otherwise: starts a job and returns
     * immediately, so a slow settings write never blocks the
     * frame loop.
     */
    fun onSetDisplaySetting(request: SyncProtocol.SetDisplaySetting) {
        scope.launch {
            runAction("set_display_setting", null, null) {
                e2eSource?.setDisplaySetting(request.setting, request.value)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Display sync isn't available on this phone.",
                    )
            }
        }
    }

    /**
     * Round 74 — profile sync: applies a linked device's
     * `set_profile` write-back through the E2E source (see
     * [E2eSyncSource.setProfile]), answered with
     * `action_result` like the display-settings write-back
     * above. The collector's re-send of the full `own_profile`
     * frame is the confirmation.
     */
    fun onSetProfile(request: SyncProtocol.SetProfile) {
        scope.launch {
            runAction("set_profile", null, null) {
                e2eSource?.setProfile(request)
                    ?: ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Profile sync isn't available on this phone.",
                    )
            }
        }
    }

    /** Cancels the stream and both collectors. Called when the session ends. */
    fun stop() {
        streamJob?.cancel()
        streamJob = null
        noteEngine?.stop()
        stickerPackEngine?.stop()
        engineJob.cancel()
    }

    /** Pushes the current default-SMS role status to this session. */
    private suspend fun sendHubStatus() {
        val current = runCatching { source.isDefaultSmsApp() }.getOrNull() ?: return
        runCatching {
            send(SyncProtocol.encodeHubStatus(SyncProtocol.HubStatus(current)))
        }
    }

    private suspend fun runStream(request: SyncProtocol.SyncRequest) {
        if (request.mode != SyncProtocol.SyncRequest.FULL &&
            request.mode != SyncProtocol.SyncRequest.NEW_ONLY
        ) {
            send(SyncProtocol.encodeError("unknown sync mode: ${request.mode}"))
            return
        }
        when (source.readiness()) {
            Readiness.NoSmsPermission -> {
                // Losing the default-SMS role can also lose READ_SMS,
                // so this error path is exactly when the desktop most
                // needs the role status — `sync_started` (its usual
                // carrier) never sends. Push it first.
                sendHubStatus()
                // Profiles need neither SMS permission nor the mirror:
                // a linked device that just restarted holds peer
                // avatars only in memory (desktop) until a snapshot
                // lands, so readiness must not strand them.
                sendOwnProfileSnapshot()
                sendPeerProfilesSnapshot()
                send(noSmsAccessError())
                return
            }
            Readiness.MirrorEmpty -> {
                sendHubStatus()
                sendOwnProfileSnapshot()
                sendPeerProfilesSnapshot()
                send(mirrorEmptyError())
                return
            }
            Readiness.Ready -> Unit
        }
        // Slice 5 — contacts are read ONCE, before `sync_started`:
        // the count feeds `total_contacts`, and the same list is
        // streamed right after `sync_started`, before the
        // conversations — no double read. A contacts failure never
        // fails message sync: it rides as `contacts_error` after
        // `sync_started` and the stream proceeds regardless.
        val contactsRead = readContacts(source)
        val totalContacts = (contactsRead as? ContactsRead.Ok)?.contacts?.size ?: 0
        val sinceId = request.sinceMessageId?.toLongOrNull() ?: 0L
        val allConversations = source.conversations()
        noteVaultIds(allConversations)
        // Vault conversation sync — everything below streams
        // the VISIBLE set: Vault rows (and their messages,
        // totals and cursor) only for a declaring session.
        val conversations = visibleConversations(allConversations)
        if (conversations.isEmpty() && allConversations.isNotEmpty()) {
            // Every conversation is in the Vault and this
            // session did not declare support: exactly the
            // mirror-empty answer, so neither the Vault's
            // existence nor its size leaks through totals.
            sendHubStatus()
            sendOwnProfileSnapshot()
            sendPeerProfilesSnapshot()
            send(mirrorEmptyError())
            return
        }
        val totalMessages = conversations.sumOf { it.messageCount.toLong() }
        val cursor = source.maxMessageId(supportsVaultConversations)
        // Round 36 phase 2 — the notes snapshot is read once, before
        // `sync_started`: the count + cursor feed the frame, and the
        // same list streams right after the conversations. A session
        // without a note source streams no notes at all.
        val notes = noteEngine?.notesForStream().orEmpty()
        val totalNotes = noteEngine?.totalNotes() ?: 0
        val noteCursor = noteEngine?.maxNoteMessageId() ?: 0L
        send(
            SyncProtocol.encodeSyncStarted(
                SyncProtocol.SyncStarted(
                    mode = request.mode,
                    totalConversations = conversations.size,
                    totalMessages = totalMessages,
                    cursorMessageId = cursor.toString(),
                    hubIsDefaultSms = source.isDefaultSmsApp(),
                    hubTunnelIp = source.tunnelIp(),
                    totalContacts = totalContacts,
                    cursorNoteMessageId = noteCursor.toString(),
                    totalNotes = totalNotes,
                ),
            ),
        )
        when (contactsRead) {
            is ContactsRead.Ok -> streamContacts(send, contactsRead.contacts)
            is ContactsRead.Error -> send(contactsError(contactsRead.code, contactsRead.message))
        }
        streamConversations(send, conversations)
        noteEngine?.streamNotesPhase(request, notes)
        if (request.mode == SyncProtocol.SyncRequest.FULL) {
            if (sinceId > 0L) streamDelta(conversations, sinceId) else streamAllMessages(conversations)
        }
        // Offline-read backfill (round 74): a peer's read that landed
        // while a linked device was offline never reaches it — the
        // delta only carries NEW messages, and the live states watch
        // only sees ids pushed this session — so the device stays on
        // "Delivered" until a full re-sync. After a FULL-mode delta,
        // push one `message_updated` per conversation with the last
        // outgoing message's current `read_at` + status
        // ([OfflineReadBackfill]). A fresh sync (sinceId == 0) needs
        // none: every message streams with its current `read_at`.
        if (request.mode == SyncProtocol.SyncRequest.FULL && sinceId > 0L) {
            OfflineReadBackfill(source, send).backfillAfterDelta(conversations, sinceId)
        }
        // Offline edit/delete backfill (E2E edit/delete slice):
        // same gap as the read backfill — an edit or deletion
        // landing while this device was offline is invisible to
        // the delta. Replay the hub's deletion tombstones on
        // EVERY sync (a new-only device holds copies too, and a
        // peer delete it missed must still remove them) and,
        // after a delta, the edited state of recent messages at
        // or below the cursor ([MessageMutationBackfill]).
        MessageMutationBackfill(source, send, supportsVaultConversations)
            .backfillAfterSync(conversations, sinceId)
        val endCursor = source.maxMessageId(supportsVaultConversations)
        val endNoteCursor = noteEngine?.maxNoteMessageId() ?: 0L
        // Val-extracted (was a 5-line nested `send(encode(...))`): keeps the
        // class under the LargeClass limit after the wrapping fixes above.
        val complete = SyncProtocol.SyncComplete(
            cursorMessageId = endCursor.toString(),
            cursorNoteMessageId = endNoteCursor.toString(),
        )
        send(SyncProtocol.encodeSyncComplete(complete))
        // Category mutes — the full set rides right after the
        // snapshot, so a fresh connection learns it without waiting
        // for a change. A null read (settings unreadable) skips the
        // frame — an empty set would wrongly unmute everything —
        // and the collector sends the set on the next change.
        source.mutedCategories()?.let {
            send(SyncProtocol.encodeCategoryMutes(SyncProtocol.CategoryMutes(it.sorted())))
        }
        // Round 57 — maps provider: the choice + marker ride right
        // after the snapshot, next to the category mutes, so a
        // fresh connection learns it without waiting for a change —
        // and a first sync adopts the phone's value (the desktop
        // has no marker yet, so any phone marker wins). A null
        // read (settings unreadable) skips the frame — a default
        // would wrongly overwrite the desktop's newer choice — and
        // the collector sends the state on the next change.
        source.mapsProvider()?.let {
            send(
                SyncProtocol.encodeMapsProvider(
                    SyncProtocol.MapsProvider(provider = it.provider, updatedAt = it.updatedAt),
                ),
            )
        }
        // Round 42 — the E2E sets ride right after the snapshot,
        // next to the category mutes, so a fresh connection learns
        // the safety numbers, verified flags and in-thread notices
        // without waiting for a change.
        sendE2eSnapshot()
        // Round 71 — the presence snapshot rides right after the
        // E2E sets, so a fresh connection learns the phone's
        // current last-seen values without waiting for the next
        // heartbeat — the backfill for the fire-and-forget
        // `presence` frames it missed while it was away.
        sendPresenceSnapshot()
        // Direct-state sync — one `direct_state` per known
        // encrypted 1:1 peer rides right after the presence
        // snapshot, so a fresh connection learns the hub's
        // direct-connection state without waiting for a change.
        sendDirectStateSnapshot()
        // Round 73 — the Encryption settings ride right after
        // the presence snapshot, so a fresh connection learns
        // the phone's toggles without waiting for a change.
        sendEncryptionSettingsSnapshot()
        // Messaging diagnostics — the hub's counts ride
        // after the Encryption settings, so a fresh
        // connection's diagnostics screen is current.
        sendMessagingDiagnosticsSnapshot()
        // Display-settings sync — the display settings ride
        // right after the Encryption settings, so a fresh
        // connection learns the phone's display choices without
        // waiting for a change.
        sendDisplaySettingsSnapshot()
        // Vault-PIN sync — the vault PIN gate state rides right
        // after the display settings, so a fresh connection
        // learns whether the Vault is PIN-gated (and the
        // verifier to check against) without waiting for a
        // change.
        sendVaultPinSnapshot()
        // Licensing — the hub's Pro/Cloud grant rides after the vault
        // PIN state, so a fresh connection learns it without waiting
        // for a change; the collector pushes later changes live.
        send(com.relay.sms.licensing.LicenseSync.currentFrame())
        // Round 74 — profile sync: the own profile and the peer
        // profiles ride right after the display settings, so a
        // fresh connection learns the phone's profile and its
        // peers' pushed profiles without waiting for a change.
        sendOwnProfileSnapshot()
        sendPeerProfilesSnapshot()
        // Round 71 — the scheduled snapshot rides right after the
        // display settings, so a fresh connection learns the
        // phone's pending schedules without waiting for a change
        // — the backfill for the live `scheduled_message_new` /
        // `scheduled_message_cancelled` frames (round 72) it missed
        // while it was away. The snapshot replaces the receiver's
        // phone-originated entries wholesale.
        sendScheduledSnapshot()
        // Round 67 item 14 — custom categories: the full state
        // rides right after the snapshot, next to the category
        // mutes, so a fresh connection learns the tabs +
        // assignments without waiting for a change. Never null —
        // an empty state is a real state (no custom categories:
        // the client clears its tabs), so the frame always goes
        // out.
        send(SyncProtocol.encodeCustomCategories(visibleCustomCategories(source.customCategories())))
        // Relay Pro — the canonical filter-rule snapshot rides
        // right after the categories it targets, so a fresh
        // connection learns the rules without waiting for a
        // change; an empty set is a real state and still sends.
        send(SyncProtocol.encodeCustomFilters(source.customFilters()))
        // Round 72 — chat backgrounds: one `set_chat_background`
        // per conversation with a non-default background rides
        // after the custom categories, so a fresh connection
        // learns the phone's backgrounds without waiting for a
        // change — the backfill for the live frames it missed
        // while it was away. A failure here must never fail the
        // message sync (see [sendChatBackgroundSnapshot]).
        sendChatBackgroundSnapshot()
        // Sticker Round B — the full sticker-pack set rides
        // last, after the chat backgrounds, so a fresh
        // connection learns the phone's packs without waiting
        // for a change and can pull the files it is missing. A
        // failure here must never fail the message sync (see
        // [StickerPackSyncEngine.sendSnapshot]).
        stickerPackEngine?.sendSnapshot()
    }

    /**
     * Round 42 — sends the full E2E sets after the snapshot. A
     * failed read skips that frame (an empty set would wrongly
     * clear the desktop's state) — and the collectors send the
     * sets on the next change. A failure here must never fail the
     * message sync: the identity-key read can fail on a device
     * whose Keystore is unhappy (round 39). A session without an
     * E2E source sends nothing.
     */
    private suspend fun sendE2eSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val peers = e2e.safetyNumbers()
            send(SyncProtocol.encodeE2eSafetyNumbers(SyncProtocol.E2eSafetyNumbers(peers)))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: e2e safety numbers unreadable, skipping")
        }
        try {
            val notices = e2e.notices()
            send(SyncProtocol.encodeE2eNotices(SyncProtocol.E2eNotices(notices)))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: e2e notices unreadable, skipping")
        }
    }

    /**
     * Round 71 — sends the presence snapshot after the E2E sets.
     * An empty snapshot is a real state (no conversation has a
     * last-seen yet: the receiver clears its map), so the frame
     * always goes out — unlike a failed read, which skips it (an
     * empty set would wrongly clear the desktop's state) — and
     * the next sync re-sends it. A failure here must never fail
     * the message sync. A session without an E2E source sends
     * nothing.
     */
    private suspend fun sendPresenceSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val entries = e2e.presenceSnapshot().filter { entry ->
                // Vault conversation sync — no Vault presence
                // entry for a non-declaring session.
                entry.conversationId.toLongOrNull()
                    ?.let { !vaultBlocked(it) } ?: true
            }
            send(SyncProtocol.encodePresenceSnapshot(SyncProtocol.PresenceSnapshot(entries)))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: presence snapshot unreadable, skipping")
        }
    }

    /**
     * Direct-state sync — sends one `direct_state` per known
     * encrypted 1:1 peer after the presence snapshot. Every
     * frame goes out even when the collector already sent the
     * same state this session: the snapshot is the
     * reconciler a reconnecting device reads, and a duplicate
     * frame is idempotent at the receiver. Vault peers are
     * withheld from a non-declaring session, like the
     * presence snapshot. A failure here must never fail the
     * message sync. A session without a direct-state source
     * sends nothing.
     */
    private suspend fun sendDirectStateSnapshot() {
        val source = directStateSource ?: return
        try {
            val states = source.directStates().filter { state ->
                state.conversationId.toLongOrNull()
                    ?.let { !vaultBlocked(it) } ?: false
            }
            directStateMutex.withLock {
                for (state in states) {
                    send(SyncProtocol.encodeDirectState(state))
                    lastDirectStates[state.conversationId] = state
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: direct states unreadable, skipping")
        }
    }

    /**
     * Direct-state sync — the live collector: the first
     * emission is the baseline — silent (the snapshot sends
     * the full set itself) — and every later change pushes
     * only the peers whose frame changed, plus a
     * `direct_enabled: false` tombstone for a peer that left
     * the set (no longer encrypted, conversation gone, or
     * this device left hub mode), so a linked device hides
     * the row instead of keeping a stale connected frame.
     * Vault peers are withheld from a non-declaring session;
     * a tombstone only ever names a peer this session was
     * already sent. A session without a direct-state source
     * collects nothing.
     */
    private suspend fun collectDirectStates() {
        val source = directStateSource ?: return
        source.observeDirectStates().drop(1).distinctUntilChanged()
            .collect { states ->
                val visible = states.filter { state ->
                    state.conversationId.toLongOrNull()
                        ?.let { !vaultBlocked(it) } ?: false
                }
                directStateMutex.withLock {
                    val current = visible.associateBy { it.conversationId }
                    for ((conversationId, previous) in lastDirectStates) {
                        if (conversationId !in current &&
                            previous.directEnabled
                        ) {
                            send(
                                SyncProtocol.encodeDirectState(
                                    previous.copy(
                                        state = SyncProtocol.DirectState
                                            .NOT_CONNECTED,
                                        retryAfterSeconds = null,
                                        directEnabled = false,
                                    ),
                                ),
                            )
                        }
                    }
                    for (state in visible) {
                        if (lastDirectStates[state.conversationId] != state) {
                            send(SyncProtocol.encodeDirectState(state))
                        }
                    }
                    lastDirectStates.clear()
                    lastDirectStates.putAll(current)
                }
            }
    }

    /**
     * Round 73 — sends the Encryption settings after the
     * presence snapshot. A null read (settings unreadable)
     * skips the frame — the defaults would wrongly overwrite a
     * linked device's newer state — and the collector sends the
     * set on the next change. A failure here must never fail the
     * message sync. A session without an E2E source sends
     * nothing.
     */
    private suspend fun sendEncryptionSettingsSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val settings = e2e.encryptionSettings() ?: return
            send(SyncProtocol.encodeEncryptionSettings(settings))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: encryption settings unreadable, skipping")
        }
    }

    /**
     * Messaging diagnostics — sends the hub's counts after
     * the Encryption settings. A null read (no counter
     * wired) skips the frame — zeroes would wrongly
     * overwrite a linked device's real numbers. A failure
     * here must never fail the message sync.
     */
    private suspend fun sendMessagingDiagnosticsSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val diagnostics = e2e.messagingDiagnostics() ?: return
            send(SyncProtocol.encodeMessagingDiagnostics(diagnostics))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: messaging diagnostics unreadable, skipping")
        }
    }

    /** Messaging diagnostics — a linked device asked for fresh counts. */
    fun onRequestMessagingDiagnostics() {
        scope.launch { sendMessagingDiagnosticsSnapshot() }
    }

    /**
     * Messaging diagnostics — a linked device set the
     * reset day on the hub. Answered with `action_result`
     * plus the fresh frame on success; no counter wired
     * answers `ok: false` with code `internal`.
     */
    fun onSetDiagnosticsResetDay(request: SyncProtocol.SetDiagnosticsResetDay) {
        scope.launch {
            val updated = runCatching {
                e2eSource?.setDiagnosticsResetDay(request.resetDay)
            }.getOrNull()
            if (updated != null) {
                send(SyncProtocol.encodeMessagingDiagnostics(updated))
            }
            runAction("set_diagnostics_reset_day", null, null) {
                if (updated != null) {
                    ActionResult(ok = true)
                } else {
                    ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Diagnostics sync isn't available on this phone.",
                    )
                }
            }
        }
    }

    /**
     * Messaging diagnostics — a linked device reset the
     * hub's counts now. Answered like
     * [onSetDiagnosticsResetDay].
     */
    fun onResetMessagingDiagnostics() {
        scope.launch {
            val updated = runCatching {
                e2eSource?.resetMessagingDiagnostics()
            }.getOrNull()
            if (updated != null) {
                send(SyncProtocol.encodeMessagingDiagnostics(updated))
            }
            runAction("reset_messaging_diagnostics", null, null) {
                if (updated != null) {
                    ActionResult(ok = true)
                } else {
                    ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.INTERNAL,
                        message = "Diagnostics sync isn't available on this phone.",
                    )
                }
            }
        }
    }

    /**
     * Display-settings sync — sends the display settings after
     * the Encryption settings. A null read (settings unreadable)
     * skips the frame — the defaults would wrongly overwrite a
     * linked device's newer state — and the collector sends the
     * set on the next change. A failure here must never fail the
     * message sync. A session without an E2E source sends
     * nothing.
     */
    private suspend fun sendDisplaySettingsSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val settings = e2e.displaySettings() ?: return
            send(SyncProtocol.encodeDisplaySettings(settings))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: display settings unreadable, skipping")
        }
    }

    /**
     * Vault-PIN sync — sends the vault PIN gate state after
     * the display settings. A null read (settings unreadable)
     * skips the frame — sending "disabled" would wrongly clear
     * a linked device's gate — and the collector sends the
     * state on the next change. A failure here must never fail
     * the message sync. A session without an E2E source sends
     * nothing.
     */
    private suspend fun sendVaultPinSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val vaultPin = e2e.vaultPin() ?: return
            send(SyncProtocol.encodeVaultPin(vaultPin))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: vault pin state unreadable, skipping")
        }
    }

    /**
     * Round 74 — sends the own profile after the display
     * settings. A null read (profile unreadable) skips the
     * frame — the defaults would wrongly overwrite a linked
     * device's newer state — and the collector sends the
     * profile on the next change. A failure here must never
     * fail the message sync. A session without an E2E source
     * sends nothing.
     */
    private suspend fun sendOwnProfileSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val profile = e2e.ownProfile() ?: return
            send(SyncProtocol.encodeOwnProfile(profile))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: own profile unreadable, skipping")
        }
    }

    /**
     * Round 74 — sends the peer profiles after the own
     * profile. An empty set is a real state (no peer has
     * pushed a profile yet: the receiver clears its map), so
     * the frame always goes out — unlike a failed read, which
     * skips it. A failure here must never fail the message
     * sync. A session without an E2E source sends nothing.
     */
    private suspend fun sendPeerProfilesSnapshot() {
        val e2e = e2eSource ?: return
        try {
            val profiles = e2e.peerProfiles()
            send(SyncProtocol.encodePeerProfiles(profiles))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: peer profiles unreadable, skipping")
        }
    }

    /**
     * Round 71 — sends the pending-schedule snapshot after the
     * encryption settings. An empty snapshot is a real state
     * (nothing pending: the receiver clears its phone-originated
     * entries), so the frame always goes out — unlike a failed
     * read, which skips it (an empty set would wrongly clear the
     * desktop's list) — and the next sync re-sends it. A failure
     * here must never fail the message sync.
     */
    private suspend fun sendScheduledSnapshot() {
        try {
            val entries = source.pendingScheduledMessages(supportsVaultConversations)
            send(SyncProtocol.encodeScheduledMessages(SyncProtocol.ScheduledMessages(entries)))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: scheduled snapshot unreadable, skipping")
        }
    }

    /**
     * Round 72 — sends the chat-background snapshot last, after
     * the custom categories: one `set_chat_background` frame per
     * conversation with a non-default background (an image, a
     * solid colour — the image bytes ride inline, already
     * downscaled by the picker, so no chunking). An empty
     * snapshot sends nothing — unlike the presence and scheduled
     * snapshots there is no "clear everything" frame, so a
     * receiver keeps whatever backgrounds it already has for
     * conversations the hub does not name; a device that was
     * offline while the hub cleared a background keeps the stale
     * one until that conversation's background next changes (the
     * live `clear` frame covers the online case). A failed read
     * skips the frames the same way — and the next sync re-sends
     * them. A failure here must never fail the message sync.
     */
    private suspend fun sendChatBackgroundSnapshot() {
        try {
            for (entry in source.chatBackgrounds()) {
                // Vault conversation sync — a Vault
                // conversation's background (image bytes
                // included) never crosses to a non-declaring
                // session.
                if (vaultBlocked(entry.conversationId)) continue
                val frame = buildSetChatBackground(
                    entry.conversationId,
                    entry.imageBytes,
                    entry.colorArgb,
                    entry.brightness,
                )
                send(SyncProtocol.encodeSetChatBackground(frame))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: chat background snapshot unreadable, skipping")
        }
    }

    /** Full mode: every conversation's messages, newest first, most-recent conversation first. */
    private suspend fun streamAllMessages(conversations: List<SyncedConversation>) {
        for (conversation in conversations) {
            streamOneConversation(conversation)
        }
    }

    private suspend fun streamOneConversation(conversation: SyncedConversation) {
        val conversationId = conversation.id.toLongOrNull() ?: return
        var beforeId: Long? = 0L
        while (beforeId != null) {
            beforeId = streamOnePage(conversation, conversationId, beforeId)
        }
    }

    /**
     * Streams one page of [conversation] below [beforeId]. Returns the
     * next `before_id`, or null when the thread is exhausted.
     */
    private suspend fun streamOnePage(
        conversation: SyncedConversation,
        conversationId: Long,
        beforeId: Long,
    ): Long? {
        val page = source.messagesBefore(conversationId, beforeId, MESSAGE_BATCH_SIZE)
        if (page.isEmpty()) return null
        val hasMore = page.size == MESSAGE_BATCH_SIZE
        val lastId = page.last().id
        send(
            SyncProtocol.encodeMessagesBatch(
                SyncProtocol.MessagesBatch(
                    conversationId = conversation.id,
                    messages = page,
                    hasMore = hasMore,
                    nextBeforeId = lastId.takeIf { hasMore },
                ),
            ),
        )
        notePushed(conversationId, page)
        return lastId.toLongOrNull().takeIf { hasMore }
    }

    /**
     * Reconnect delta: only the messages above [sinceId], per
     * conversation, oldest first. The batches carry `has_more: false`
     * — there is no `before_id` continuation for a delta range; the
     * desktop gap-fills older history via `messages_request` instead.
     */
    private suspend fun streamDelta(conversations: List<SyncedConversation>, sinceId: Long) {
        for (conversation in conversations) {
            streamConversationDelta(conversation, sinceId)
        }
    }

    private suspend fun streamConversationDelta(conversation: SyncedConversation, sinceId: Long) {
        val conversationId = conversation.id.toLongOrNull() ?: return
        val delta = source.messagesAfter(conversationId, sinceId)
        if (delta.isEmpty()) return
        delta.chunked(MESSAGE_BATCH_SIZE).forEach { chunk ->
            send(
                SyncProtocol.encodeMessagesBatch(
                    SyncProtocol.MessagesBatch(
                        conversationId = conversation.id,
                        messages = chunk,
                        hasMore = false,
                    ),
                ),
            )
        }
        notePushed(conversationId, delta)
    }

    private suspend fun runMessagesRequest(request: SyncProtocol.MessagesRequest) {
        val conversationId = request.conversationId.toLongOrNull()
        if (conversationId == null) {
            send(SyncProtocol.encodeError("unknown conversation: ${request.conversationId}"))
            return
        }
        val all = source.conversations()
        noteVaultIds(all)
        val known = visibleConversations(all).any { it.id == request.conversationId }
        if (!known) {
            send(SyncProtocol.encodeError("unknown conversation: ${request.conversationId}"))
            return
        }
        val beforeId = request.beforeId?.toLongOrNull() ?: 0L
        val limit = (request.limit ?: MESSAGE_BATCH_SIZE).coerceIn(1, MESSAGE_BATCH_SIZE)
        val page = source.messagesBefore(conversationId, beforeId, limit)
        val hasMore = page.size == limit
        val lastId = page.lastOrNull()?.id
        send(
            SyncProtocol.encodeMessagesBatch(
                SyncProtocol.MessagesBatch(
                    conversationId = request.conversationId,
                    messages = page,
                    hasMore = hasMore,
                    nextBeforeId = lastId.takeIf { hasMore },
                ),
            ),
        )
        notePushed(conversationId, page)
    }

    private suspend fun runSendMessage(request: SyncProtocol.SendMessage) {
        val conversationId = request.conversationId.toLongOrNull()
        if (conversationId == null) {
            send(
                SyncProtocol.encodeMessageFailed(
                    SyncProtocol.MessageFailed(
                        clientMessageId = request.clientMessageId,
                        conversationId = request.conversationId,
                        code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                        message = "Conversation not found.",
                    ),
                ),
            )
            return
        }
        if (vaultBlocked(conversationId)) {
            // Vault conversation sync — a non-declaring
            // session sending into a Vault conversation gets
            // the unknown answer, exactly as before.
            send(
                SyncProtocol.encodeMessageFailed(
                    SyncProtocol.MessageFailed(
                        clientMessageId = request.clientMessageId,
                        conversationId = request.conversationId,
                        code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                        message = "Conversation not found.",
                    ),
                ),
            )
            return
        }
        // An unparseable reply id is tolerated like a dangling one
        // (the phone's own send path renders a placeholder quote) —
        // the reply is dropped, the message still goes out.
        val replyToMessageId = request.replyToMessageId?.toLongOrNull()
        val result = source.sendMessage(
            request.clientMessageId,
            conversationId,
            request.body,
            replyToMessageId,
            request.attachments?.map { it.toInput() },
        )
        when (result) {
            is SendResult.Sent -> send(
                SyncProtocol.encodeMessageSent(
                    SyncProtocol.MessageSent(
                        clientMessageId = request.clientMessageId,
                        messageId = result.messageId.toString(),
                        conversationId = request.conversationId,
                        status = result.status,
                        blockedCount = result.blockedCount,
                    ),
                ),
            )
            is SendResult.Failed -> send(
                SyncProtocol.encodeMessageFailed(
                    SyncProtocol.MessageFailed(
                        clientMessageId = request.clientMessageId,
                        conversationId = request.conversationId,
                        code = result.code,
                        message = result.message,
                    ),
                ),
            )
        }
    }

    /**
     * Runs one write-back action and answers `action_result`.
     * [conversationId] is the raw wire string (parsed here; an
     * unparseable id answers `unknown_conversation`, never a crash).
     * `mark_all_read` passes null and its [call] ignores the id. A
     * thrown error answers `ok: false` with `internal` — the socket
     * stays up, and the desktop reverts its optimistic change.
     * [category] echoes back on `action_result` for category
     * actions (only `set_category_muted` sets it). [address]
     * echoes back on `action_result` for address actions (only
     * `set_e2e_verified` / `retry_e2e_probe` set it).
     */
    private suspend fun runAction(
        action: String,
        conversationId: String?,
        messageId: String?,
        category: String? = null,
        address: String? = null,
        call: suspend (conversationId: Long) -> ActionResult,
    ) {
        val result = try {
            val id = conversationId?.toLongOrNull()
            if (id != null && vaultBlocked(id)) {
                // Vault conversation sync — a non-declaring
                // session addressing a Vault conversation
                // gets the unknown answer, exactly as before
                // Vault sync existed. (`set_vault` move-in
                // names a non-Vault row, so it passes; move-in
                // of an already-Vault row and every move-out
                // land here.)
                ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Conversation not found.",
                )
            } else if (conversationId != null && id == null) {
                ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Conversation not found.",
                )
            } else {
                call(id ?: 0L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: action $action failed")
            ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The action could not be applied.",
            )
        }
        runCatching {
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = action,
                        conversationId = conversationId,
                        messageId = messageId,
                        address = address,
                        category = category,
                        ok = result.ok,
                        code = result.code,
                        message = result.message,
                        // Desktop encryption-box update — only a
                        // successful `retry_e2e_probe` that spent
                        // the last budget slot sets this; null
                        // everywhere else, so the wire field is
                        // absent (the phone's JSON drops nulls).
                        budgetExhausted = result.budgetExhausted.takeIf { it },
                    ),
                ),
            )
        }
    }

    /**
     * Records pushed messages: advances the live path's
     * per-conversation max id (so the conversation collector never
     * re-pushes them) and slides the states watch over the most
     * recent ids. The state each message carried in its push
     * frame is recorded in [pushedStates] BEFORE the id joins
     * the watch, so the states collector's first sighting of the
     * id can be compared against what the client was actually
     * told (see [collectMessageStates]); entries whose ids slid
     * out of the watch are pruned, keeping the map bounded.
     */
    private fun notePushed(conversationId: Long, messages: List<SyncedMessage>) {
        if (messages.isEmpty()) return
        val ids = messages.mapNotNull { it.id.toLongOrNull() }
        val maxId = ids.maxOrNull() ?: return
        maxSentByConversation.compute(conversationId) { _, previous ->
            maxOf(previous ?: liveBaselineId ?: maxId, maxId)
        }
        for (message in messages) {
            val id = message.id.toLongOrNull() ?: continue
            pushedStates[id] = MessageState(
                id = id,
                conversationId = message.conversationId.toLongOrNull() ?: conversationId,
                status = message.status,
                reaction = message.reaction,
                reactionBy = message.reactionBy,
                reactionIsOwn = message.reactionIsOwn,
                read = message.read,
                starred = message.starred,
                readAt = message.readAt,
                body = message.body,
                editedAt = message.editedAt,
                editRevision = message.editRevision,
                e2eMessageId = message.e2eMessageId,
                errorCode = message.errorCode,
                viaDirect = message.viaDirect,
            )
        }
        watchedIds.update { current -> (current + ids).distinct().takeLast(WATCHED_STATES_LIMIT) }
        pushedStates.keys.retainAll(watchedIds.value.toSet())
    }

    /**
     * Conversation collector: diffs each list emission against the
     * last snapshot and pushes what changed. The first emission is
     * the baseline — silent, it only seeds the per-conversation max
     * ids (the initial stream sends the snapshot itself).
     *
     * The diff compares whole DTOs: draft keystrokes and appearance
     * changes rewrite the conversation row and re-emit the Flow, but
     * neither field is in the DTO, so equal DTOs mean nothing
     * sync-relevant changed and nothing is pushed.
     */
    private suspend fun collectConversations() {
        // The baseline read retries until it succeeds — never a
        // 0 default (see [liveBaselineId]). Live push stays silent
        // meanwhile; the sync stream still delivers everything.
        while (liveBaselineId == null) {
            try {
                liveBaselineId = source.maxMessageId(includeVault = true)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "SyncEngine: live baseline read failed, retrying")
                delay(BASELINE_RETRY_MS)
            }
        }
        var firstEmission = true
        source.observeConversations().collect { list ->
            noteVaultIds(list)
            // Vault conversation sync — the diff runs on the
            // VISIBLE set, so a move into the Vault reads as
            // `conversation_deleted` to a non-declaring
            // session (and a move out as a fresh
            // `conversation_updated`), while a declaring
            // session sees the row update with its flag. The
            // max-sent seeding covers ALL rows either way, so
            // a later declaration never replays Vault history
            // as `message_new`.
            val visible = visibleConversations(list)
            val snapshot = visible.associateBy { it.id }
            if (firstEmission) {
                firstEmission = false
                baselineMaxSent(list)
            } else {
                baselineMaxSent(list)
                pushConversationDiff(lastConversations, snapshot, visible)
            }
            lastConversations = snapshot
        }
    }

    /** Seeds the live path's per-conversation max ids at the session baseline. */
    private fun baselineMaxSent(list: List<SyncedConversation>) {
        val baseline = liveBaselineId ?: return
        for (conversation in list) {
            conversation.id.toLongOrNull()?.let { id ->
                maxSentByConversation.putIfAbsent(id, baseline)
            }
        }
    }

    private suspend fun pushConversationDiff(
        previous: Map<String, SyncedConversation>,
        snapshot: Map<String, SyncedConversation>,
        list: List<SyncedConversation>,
    ) {
        for (id in previous.keys - snapshot.keys) {
            send(
                SyncProtocol.encodeConversationDeleted(
                    SyncProtocol.ConversationDeleted(conversationId = id),
                ),
            )
            id.toLongOrNull()?.let { maxSentByConversation.remove(it) }
        }
        for (conversation in list) {
            val old = previous[conversation.id]
            val conversationId = conversation.id.toLongOrNull()
            when {
                old == null -> {
                    val baseline = liveBaselineId
                    if (conversationId != null && baseline != null) {
                        maxSentByConversation.putIfAbsent(conversationId, baseline)
                    }
                    send(
                        SyncProtocol.encodeConversationUpdated(
                            SyncProtocol.ConversationUpdated(conversation),
                        ),
                    )
                    // A new conversation arrives with its first
                    // message(s) — push them, or the desktop shows
                    // the thread but never notifies for it (it
                    // notifies only from `message_new`). The baseline
                    // seeded above keeps older messages out.
                    conversationId?.let { pushNewMessages(it) }
                }
                conversation != old -> {
                    send(
                        SyncProtocol.encodeConversationUpdated(
                            SyncProtocol.ConversationUpdated(conversation),
                        ),
                    )
                    val hasNewMessages = conversation.lastMessageAt > old.lastMessageAt ||
                        conversation.messageCount > old.messageCount
                    if (conversationId != null && hasNewMessages) {
                        pushNewMessages(conversationId)
                    }
                }
            }
        }
    }

    /** Pushes the messages that arrived in [conversationId] since the last push, oldest first. */
    private suspend fun pushNewMessages(conversationId: Long) {
        // Vault conversation sync — never push a Vault
        // conversation's messages to a non-declaring session
        // (the media-key-arrival path lands here directly,
        // bypassing the visible diff).
        if (vaultBlocked(conversationId)) return
        // No baseline yet (its read is still retrying): push
        // nothing rather than everything (see [liveBaselineId]).
        val afterId = maxSentByConversation[conversationId] ?: liveBaselineId ?: return
        val fresh = source.messagesAfter(conversationId, afterId)
        if (fresh.isEmpty()) return
        for (message in fresh) {
            send(SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(message)))
        }
        notePushed(conversationId, fresh)
    }

    /**
     * States watch: a bounded Flow over the ids of the most recent
     * messages pushed this session, re-subscribed via `flatMapLatest`
     * as the id set slides. Any emission differing from the last-sent
     * states (status, reaction, read, starred, read_at) pushes a
     * `message_updated` with only the changed fields.
     *
     * A first sighting of an id is compared against the state its
     * push frame carried ([pushedStates]), not silently taken as
     * the baseline: a status flip (pending → sent) or a read_at
     * stamp landing between the `message_new` push and this
     * flow's first emission for the id would otherwise be
     * swallowed, and the client would stick on the pushed state
     * ("Sending…") until some later change happened to re-emit.
     * The pushed entry is consumed at that first sighting, so a
     * later reappearance after an absence is a plain baseline
     * again, as before; an id with no pushed entry (never pushed
     * this session) is likewise recorded, not pushed.
     */
    private suspend fun collectMessageStates() {
        // Each emission is tagged with the id set it was queried
        // for: the deletion check below must only judge ids the
        // emission actually covered, or a stale emission (queried
        // before a just-pushed id joined the watch) would read
        // that id as deleted.
        watchedIds.flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(ids to emptyList())
            } else {
                source.observeMessageStates(ids).map { states -> ids to states }
            }
        }.collect { (queriedIds, rawStates) ->
            // Vault conversation sync — a non-declaring
            // session's watched Vault messages read as
            // vanished (the deletion path below), never as
            // updates. Asked of the source per conversation
            // in this emission, fail-closed, so a move into
            // the Vault cannot race one last update through.
            val states = if (supportsVaultConversations) {
                rawStates
            } else {
                val blocked = rawStates.map { it.conversationId }.distinct()
                    .filter { vaultBlocked(it) }.toSet()
                if (blocked.isEmpty()) {
                    rawStates
                } else {
                    rawStates.filter { it.conversationId !in blocked }
                }
            }
            for (state in states) {
                val pushed = pushedStates.remove(state.id)
                val old = lastStates[state.id] ?: pushed
                // E2E edit/delete — body / edited markers only
                // count as a change when the edit revision moved
                // (see buildMessageUpdated): the stored body of a
                // media message differs from its push frame's
                // caption, and that difference alone must not
                // emit an empty update.
                val comparable = if (old != null && old.editRevision == state.editRevision) {
                    // Media delete: e2eMessageId is NOT copied —
                    // a UUID stamped when key and part meet must
                    // reach linked devices so they can offer
                    // delete-for-everyone.
                    old.copy(
                        body = state.body,
                        editedAt = state.editedAt,
                    )
                } else {
                    old
                }
                if (comparable != null && comparable != state) {
                    send(buildMessageUpdated(comparable, state))
                }
            }
            // E2E edit/delete — a watched id that was present in
            // the last emission and is now absent was deleted on
            // the hub (or its conversation moved to the vault,
            // which must also drop the copy here): push
            // `message_deleted` so this session drops it live.
            // Only ids a previous emission actually returned are
            // judged — a just-pushed id the states query has not
            // covered yet is not a deletion. Ids that merely slid
            // out of the watch are not deletions either — the
            // watch-membership check keeps a stale emission from
            // reading them as gone. This is what carries a
            // phone-UI or peer-originated deletion to connected
            // sessions; the explicit broadcast covers
            // client-originated ones for every session at once.
            val present = states.mapTo(HashSet()) { it.id }
            val queried = queriedIds.toSet()
            val vanished = lastStates.values.filter { it.id in queried && it.id !in present }
            if (vanished.isNotEmpty()) {
                // One batch frame for the whole vanished set: a
                // deleted HD transfer's chunks leave this session
                // in a single update, never half-deleted.
                for (gone in vanished) pushedStates.remove(gone.id)
                val rows = vanished.map { gone ->
                    SyncProtocol.MessageDeleted(
                        messageId = gone.id.toString(),
                        conversationId = gone.conversationId.toString(),
                    )
                }
                if (rows.size > 1) {
                    send(
                        SyncProtocol.encodeMessagesDeleted(
                            SyncProtocol.MessagesDeleted(rows),
                        ),
                    )
                }
                // Per-row frames follow for older linked clients;
                // current clients already dropped the rows.
                for (row in rows) send(SyncProtocol.encodeMessageDeleted(row))
            }
            lastStates = states.associateBy { it.id }
        }
    }

    /**
     * Category-mute collector: the first emission is the baseline —
     * silent (the snapshot sends the full set itself) — and every
     * later change pushes a `category_mutes` with the full set, so
     * the desktop replaces its list wholesale.
     * `distinctUntilChanged` swallows the re-emissions an unrelated
     * settings write causes upstream (the flow re-emits on every
     * write, muted or not).
     */
    private suspend fun collectCategoryMutes() {
        source.observeMutedCategories().drop(1).distinctUntilChanged().collect { muted ->
            send(SyncProtocol.encodeCategoryMutes(SyncProtocol.CategoryMutes(muted.sorted())))
        }
    }

    /**
     * Round 57 — maps-provider collector: the first emission is
     * the baseline — silent (the snapshot sends the state itself)
     * — and every later change pushes a `maps_provider` with the
     * choice + marker, so the desktop applies it when the marker
     * is newer (or equal — the phone wins ties) and pushes its
     * own newer value back when its marker is newer.
     * `distinctUntilChanged` swallows the re-emissions an unrelated
     * settings write causes upstream (the flow re-emits on every
     * write, muted or not).
     */
    private suspend fun collectMapsProvider() {
        source.observeMapsProvider().drop(1).distinctUntilChanged().collect { state ->
            send(
                SyncProtocol.encodeMapsProvider(
                    SyncProtocol.MapsProvider(provider = state.provider, updatedAt = state.updatedAt),
                ),
            )
        }
    }

    /**
     * Round 67 item 14 — custom-category collector: the first
     * emission is the baseline — silent (the snapshot sends the
     * full state itself) — and every later change pushes a
     * `custom_categories` with the full state, so the client
     * replaces its tabs + assignments wholesale.
     * `distinctUntilChanged` swallows the re-emissions an unrelated
     * conversation / settings write causes upstream (the flow
     * re-emits on every conversation-row change, assigned or not).
     */
    private suspend fun collectCustomCategories() {
        source.observeCustomCategories().drop(1).distinctUntilChanged().collect { state ->
            send(SyncProtocol.encodeCustomCategories(visibleCustomCategories(state)))
        }
    }

    /**
     * Relay Pro — filter-rule collector: the first emission is
     * the baseline (the snapshot sends the set itself) and every
     * later change pushes the full `custom_filters` set, so
     * every linked device replaces its rules wholesale.
     */
    private suspend fun collectCustomFilters() {
        source.observeCustomFilters().drop(1).distinctUntilChanged().collect { state ->
            send(SyncProtocol.encodeCustomFilters(state))
        }
    }

    /**
     * Round 42 — safety-number collector: the first emission is
     * the baseline — silent (the snapshot sends the full set
     * itself) — and every later change pushes an
     * `e2e_safety_numbers` with the full set, so the desktop
     * replaces its list wholesale. `distinctUntilChanged`
     * swallows the re-emissions an unrelated peer-table write
     * causes upstream (Room re-emits on every write). A session
     * without an E2E source collects nothing.
     */
    private suspend fun collectE2eSafetyNumbers() {
        val e2e = e2eSource ?: return
        e2e.observeSafetyNumbers().drop(1).distinctUntilChanged().collect { peers ->
            send(SyncProtocol.encodeE2eSafetyNumbers(SyncProtocol.E2eSafetyNumbers(peers)))
        }
    }

    /**
     * Round 42 — notice collector: the first emission is the
     * baseline — silent (the snapshot sends the full set itself)
     * — and every later change pushes an `e2e_notices` with the
     * full set, so the desktop replaces its list wholesale.
     * `distinctUntilChanged` swallows the re-emissions an
     * unrelated notice-table write causes upstream. A session
     * without an E2E source collects nothing.
     */
    private suspend fun collectE2eNotices() {
        val e2e = e2eSource ?: return
        e2e.observeNotices().drop(1).distinctUntilChanged().collect { notices ->
            send(SyncProtocol.encodeE2eNotices(SyncProtocol.E2eNotices(notices)))
        }
    }

    /**
     * Round 73 — encryption-settings collector: the first
     * emission is the baseline — silent (the snapshot sends the
     * set itself) — and every later change pushes an
     * `encryption_settings` with the full set, so a linked device
     * replaces its toggles wholesale. `distinctUntilChanged`
     * swallows the re-emissions an unrelated settings write
     * causes upstream (the flow re-emits on every write). A
     * session without an E2E source collects nothing.
     */
    private suspend fun collectEncryptionSettings() {
        val e2e = e2eSource ?: return
        e2e.observeEncryptionSettings().drop(1).distinctUntilChanged().collect { settings ->
            send(SyncProtocol.encodeEncryptionSettings(settings))
        }
    }

    /**
     * Display-settings sync — display-settings collector: the
     * first emission is the baseline — silent (the snapshot
     * sends the set itself) — and every later change pushes a
     * `display_settings` with the full set, so a linked device
     * replaces its display values wholesale.
     * `distinctUntilChanged` swallows the re-emissions an
     * unrelated settings write causes upstream (the flow
     * re-emits on every write). A session without an E2E source
     * collects nothing.
     */
    private suspend fun collectDisplaySettings() {
        val e2e = e2eSource ?: return
        e2e.observeDisplaySettings().drop(1).distinctUntilChanged().collect { settings ->
            send(SyncProtocol.encodeDisplaySettings(settings))
        }
    }

    /**
     * Vault-PIN sync — vault-PIN collector: the first emission
     * is the baseline — silent (the snapshot sends the state
     * itself) — and every later change (PIN set, changed, or
     * disabled on the phone) pushes a `vault_pin` with the full
     * gate state, so a linked device replaces its verifier
     * wholesale. `distinctUntilChanged` swallows the
     * re-emissions an unrelated settings write causes upstream.
     * A session without an E2E source collects nothing.
     */
    private suspend fun collectVaultPin() {
        val e2e = e2eSource ?: return
        e2e.observeVaultPin().drop(1).distinctUntilChanged().collect { vaultPin ->
            send(SyncProtocol.encodeVaultPin(vaultPin))
        }
    }

    /**
     * Round 74 — profile sync: the own-profile collector — the
     * first emission is the baseline (the snapshot sends the
     * profile itself) and every later change pushes an
     * `own_profile` with the full profile, so a linked device
     * replaces its profile wholesale. A session without an E2E
     * source collects nothing.
     */
    private suspend fun collectOwnProfile() {
        val e2e = e2eSource ?: return
        e2e.observeOwnProfile().drop(1).distinctUntilChanged().collect { profile ->
            send(SyncProtocol.encodeOwnProfile(profile))
        }
    }

    /**
     * Round 74 — profile sync: the peer-profiles collector —
     * the first emission is the baseline (the snapshot sends
     * the set itself) and every later change pushes a
     * `peer_profiles` with the full set, so a linked device
     * replaces its peer profiles wholesale. A session without
     * an E2E source collects nothing.
     */
    private suspend fun collectPeerProfiles() {
        val e2e = e2eSource ?: return
        e2e.observePeerProfiles().drop(1).distinctUntilChanged().collect { profiles ->
            send(SyncProtocol.encodePeerProfiles(profiles))
        }
    }

    /**
     * Round 48 — media-key-arrival collector: a pending encrypted
     * media message is WITHHELD from the desktop until its key
     * arrives, and the key arrival changes no message row — so
     * the conversation watch would never fire for it. On each
     * arrival, the owning conversation (if the part already
     * arrived) is re-pushed: `messagesAfter` re-includes the
     * newly decryptable message even when later messages were
     * already pushed past its id. A session without an E2E
     * source collects nothing. No `drop(1)`: the arrivals flow
     * replays its last id to a fresh collector, and a redundant
     * re-push is a no-op at the source (the message is no longer
     * withheld) — the replay closes the race between the
     * snapshot read and this collector's start.
     */
    private suspend fun collectMediaKeyArrivals() {
        val e2e = e2eSource ?: return
        e2e.observeMediaKeyArrivals().collect { fileId ->
            val conversationId = e2e.conversationForMediaKey(fileId) ?: return@collect
            pushNewMessages(conversationId)
        }
    }

    companion object {
        /** Conversations per `conversations` batch. */
        const val CONVERSATION_BATCH_SIZE = 100

        /** Contacts per `contacts` batch. */
        const val CONTACT_BATCH_SIZE = 100

        /** Messages per `messages_batch` page. */
        const val MESSAGE_BATCH_SIZE = 200

        /** How many recent message ids the states watch follows. */
        const val WATCHED_STATES_LIMIT = 200

        /** Retry pause for the live-baseline read (see [liveBaselineId]). */
        const val BASELINE_RETRY_MS = 1_000L
    }
}

/** Wire attachment entry → the source's send input; the fields map 1:1. */
private fun SyncProtocol.SendAttachment.toInput(): SendAttachmentInput = SendAttachmentInput(
    uploadIndex = uploadIndex,
    stickerEmoji = stickerEmoji,
    mimeType = mimeType,
    fileName = fileName,
    width = width,
    height = height,
    durationMs = durationMs,
    stickerPackId = stickerPackId,
    stickerFile = stickerFile,
)

/** Lowercase hex, no separators — the wire's SHA-256 shape. */
private fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xFF
        chars[index * 2] = digits[value shr 4]
        chars[index * 2 + 1] = digits[value and 0x0F]
    }
    return chars.concatToString()
}

/**
 * Streams the conversation snapshot in batches of 100. Even with
 * nothing to sync, the desktop needs the frame: `has_more: false`
 * is what tells it the list is complete. File scope, not a class
 * member: it touches no engine state beyond the send lambda, and
 * the class is at the Detekt function limit.
 */
private suspend fun streamConversations(
    send: suspend (String) -> Unit,
    conversations: List<SyncedConversation>,
) {
    if (conversations.isEmpty()) {
        send(
            SyncProtocol.encodeConversations(
                SyncProtocol.Conversations(conversations = emptyList(), hasMore = false),
            ),
        )
        return
    }
    val batches = conversations.chunked(SyncEngine.CONVERSATION_BATCH_SIZE)
    batches.forEachIndexed { index, batch ->
        send(
            SyncProtocol.encodeConversations(
                SyncProtocol.Conversations(
                    conversations = batch,
                    hasMore = index < batches.lastIndex,
                ),
            ),
        )
    }
}

/** Builds the partial `message_updated` frame: only changed fields are present. */
private fun buildMessageUpdated(old: MessageState, new: MessageState): String {
    // Round 54 — the reaction's author rides with the reaction: when
    // the emoji changes, the author fields are sent even if only one
    // of them moved (an older client reads absent as not-mine, which
    // is the safe default). A removal clears the author's fields on
    // the client via `reaction_removed`, so nothing extra rides then.
    val reactionChanged = new.reaction != old.reaction
    val updated = SyncProtocol.MessageUpdated(
        messageId = new.id.toString(),
        conversationId = new.conversationId.toString(),
        status = new.status.takeIf { it != old.status },
        reaction = new.reaction.takeIf { reactionChanged },
        reactionBy = new.reactionBy.takeIf { reactionChanged || it != old.reactionBy },
        reactionIsOwn = new.reactionIsOwn.takeIf { reactionChanged || it != old.reactionIsOwn },
        reactionRemoved = old.reaction != null && new.reaction == null,
        read = new.read.takeIf { it != old.read },
        starred = new.starred.takeIf { it != old.starred },
        // Round 69 — a receipt landing moves read_at null → the
        // first-read time, which is the only read_at change the
        // watch can ever see (the hub stamps it once, never
        // rewrites it); absent while unchanged.
        readAt = new.readAt.takeIf { it != old.readAt },
        // E2E edit/delete — the body rides ONLY when the edit
        // revision moved: the stored body of a media message can
        // differ from the caption its push frame carried, and
        // forwarding that difference would wipe the client's
        // caption. edited_at / edit_revision / e2e_message_id
        // ride with it so the receiver can order edits and
        // render the marker.
        body = new.body.takeIf { new.editRevision != old.editRevision },
        editedAt = new.editedAt.takeIf { new.editRevision != old.editRevision },
        editRevision = new.editRevision.takeIf { it != old.editRevision },
        e2eMessageId = new.e2eMessageId.takeIf {
            new.editRevision != old.editRevision || new.e2eMessageId != old.e2eMessageId
        },
        // Terminal error rides the partial update so linked devices
        // can tell May-have-sent (watchdog/ambiguous) from definite
        // Failed; a clear needs its own flag (nulls are omitted).
        errorCode = new.errorCode.takeIf { it != old.errorCode },
        errorCodeCleared = old.errorCode != null && new.errorCode == null,
        // Direct bolt rides only the false -> true stamp.
        viaDirect = true.takeIf { new.viaDirect && !old.viaDirect },
    )
    return SyncProtocol.encodeMessageUpdated(updated)
}

// -- Phase 2: scheduled sends (file scope, like the Slice 4 runners:
// the runner touches no engine state beyond the source and the send
// lambda, and the class is at the Detekt function limit) -------------

/** Runs one `schedule_message`: answered with `message_scheduled` or `message_failed`. */
private suspend fun runScheduleMessage(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.ScheduleMessage,
    supportsVaultConversations: Boolean,
) {
    val conversationId = request.conversationId.toLongOrNull()
    if (conversationId == null) {
        send(
            SyncProtocol.encodeMessageFailed(
                SyncProtocol.MessageFailed(
                    clientMessageId = request.clientMessageId,
                    conversationId = request.conversationId,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Conversation not found.",
                ),
            ),
        )
        return
    }
    if (!supportsVaultConversations &&
        runCatching { source.isVaultConversation(conversationId) }.getOrDefault(true)
    ) {
        // Vault conversation sync — scheduling into a Vault
        // conversation is unknown to a non-declaring session.
        send(
            SyncProtocol.encodeMessageFailed(
                SyncProtocol.MessageFailed(
                    clientMessageId = request.clientMessageId,
                    conversationId = request.conversationId,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Conversation not found.",
                ),
            ),
        )
        return
    }
    when (
        val result = source.scheduleMessage(
            request.clientMessageId,
            conversationId,
            request.body,
            request.sendAt,
            request.recurrence,
        )
    ) {
        is ScheduleResult.Scheduled -> send(
            SyncProtocol.encodeMessageScheduled(
                SyncProtocol.MessageScheduled(
                    clientMessageId = request.clientMessageId,
                    messageId = result.messageId.toString(),
                    conversationId = request.conversationId,
                    sendAt = result.sendAt,
                    recurrence = result.recurrence,
                ),
            ),
        )
        is ScheduleResult.Failed -> send(
            SyncProtocol.encodeMessageFailed(
                SyncProtocol.MessageFailed(
                    clientMessageId = request.clientMessageId,
                    conversationId = request.conversationId,
                    code = result.code,
                    message = result.message,
                ),
            ),
        )
    }
}

private fun scheduleFailedInternal(request: SyncProtocol.ScheduleMessage): String =
    SyncProtocol.encodeMessageFailed(
        SyncProtocol.MessageFailed(
            clientMessageId = request.clientMessageId,
            conversationId = request.conversationId,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The message could not be scheduled.",
        ),
    )

/** Runs one `cancel_scheduled`: answered with `schedule_cancelled` or `message_failed`. */
private suspend fun runCancelScheduled(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.CancelScheduled,
) {
    when (val result = source.cancelScheduledMessage(request.clientMessageId)) {
        CancelResult.Cancelled -> send(
            SyncProtocol.encodeScheduleCancelled(
                SyncProtocol.ScheduleCancelled(clientMessageId = request.clientMessageId),
            ),
        )
        is CancelResult.Failed -> send(
            SyncProtocol.encodeMessageFailed(
                SyncProtocol.MessageFailed(
                    clientMessageId = request.clientMessageId,
                    // A cancel carries no conversation — the desktop
                    // matches a cancel failure by client_message_id.
                    conversationId = "",
                    code = result.code,
                    message = result.message,
                ),
            ),
        )
    }
}

private fun cancelFailedInternal(request: SyncProtocol.CancelScheduled): String =
    SyncProtocol.encodeMessageFailed(
        SyncProtocol.MessageFailed(
            clientMessageId = request.clientMessageId,
            conversationId = "",
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The scheduled message could not be cancelled.",
        ),
    )

/** Runs one `cancel_scheduled_by_id`: answered with `schedule_cancelled` or `message_failed`. */
private suspend fun runCancelScheduledById(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.CancelScheduledById,
    supportsVaultConversations: Boolean,
) {
    // An id that is not a number names no row: idempotent, like
    // an unknown id — ack as cancelled, never a protocol violation
    // (the frame itself is well-formed).
    val messageId = request.messageId.toLongOrNull()
    if (messageId == null) {
        send(
            SyncProtocol.encodeScheduleCancelled(
                SyncProtocol.ScheduleCancelled(messageId = request.messageId),
            ),
        )
        return
    }
    when (val result = source.cancelScheduledMessageById(messageId, supportsVaultConversations)) {
        CancelResult.Cancelled -> send(
            SyncProtocol.encodeScheduleCancelled(
                SyncProtocol.ScheduleCancelled(messageId = request.messageId),
            ),
        )
        is CancelResult.Failed -> send(
            SyncProtocol.encodeMessageFailed(
                SyncProtocol.MessageFailed(
                    // A cancel by row id carries no client key —
                    // the desktop matches the failure by its
                    // outstanding request, via `message_id` — and
                    // no conversation.
                    clientMessageId = "",
                    conversationId = "",
                    code = result.code,
                    message = result.message,
                    messageId = request.messageId,
                ),
            ),
        )
    }
}

private fun cancelByIdFailedInternal(request: SyncProtocol.CancelScheduledById): String =
    SyncProtocol.encodeMessageFailed(
        SyncProtocol.MessageFailed(
            clientMessageId = "",
            conversationId = "",
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The scheduled message could not be cancelled.",
            messageId = request.messageId,
        ),
    )

// -- Create conversation (file scope, like the Slice 4 runners: the
// runner touches no engine state beyond the source and the send
// lambda, and the class is at the Detekt function limit) -------------

/**
 * Runs one `create_conversation`: answered with
 * `conversation_created` (the full conversation, the same shape as
 * one entry in the `conversations` batches) or `action_result`
 * (`ok: false` — no `conversation_id`, none exists yet).
 */
private suspend fun runCreateConversation(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.CreateConversation,
    supportsVaultConversations: Boolean,
) {
    when (val result = source.createConversation(request.addresses, request.customName)) {
        is CreateConversationResult.Created -> if (
            result.conversation.inVault && !supportsVaultConversations
        ) {
            // Vault conversation sync — the addresses named
            // an existing Vault conversation: a non-declaring
            // session learns nothing about it, not even that
            // it exists. (The hub row itself is untouched
            // apart from any custom name the frame carried,
            // which `findOrCreate` applies before this gate
            // can see the placement.)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "create_conversation",
                        ok = false,
                        code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                        message = "Conversation not found.",
                    ),
                ),
            )
        } else {
            send(
                SyncProtocol.encodeConversationCreated(
                    SyncProtocol.ConversationCreated(result.conversation),
                ),
            )
        }
        is CreateConversationResult.Failed -> send(
            SyncProtocol.encodeActionResult(
                SyncProtocol.ActionResult(
                    action = "create_conversation",
                    ok = false,
                    code = result.code,
                    message = result.message,
                ),
            ),
        )
    }
}

private fun createFailedInternal(): String =
    SyncProtocol.encodeActionResult(
        SyncProtocol.ActionResult(
            action = "create_conversation",
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The conversation could not be created.",
        ),
    )

// -- Round 3: contact photo (file scope, like the Slice 4 runners:
// the runner touches no engine state beyond the source and the send
// lambda, and the class is at the Detekt function limit) -------------

/**
 * Runs one `set_contact_photo`: the photo decodes (base64url, the
 * protocol's byte alphabet), the size is checked against
 * [SyncProtocol.MAX_CONTACT_PHOTO_BYTES], and the source writes it
 * to the contact — answered with `action_result` either way (the
 * address echoed, so the desktop attributes the reply to one pick).
 * Undecodable or empty bytes are `invalid_request`; an oversized
 * photo is `photo_too_large`; the source's own failures (no
 * contact, no write permission) ride through as-is.
 */
private suspend fun runSetContactPhoto(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.SetContactPhoto,
) {
    val bytes = runCatching {
        Base64.getUrlDecoder().decode(QrPairing.padBase64(request.photoBase64Url))
    }.getOrNull()
    val result = when {
        bytes == null || bytes.isEmpty() -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INVALID_REQUEST,
            message = "That photo couldn't be read.",
        )
        bytes.size > SyncProtocol.MAX_CONTACT_PHOTO_BYTES -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.PHOTO_TOO_LARGE,
            message = "That photo is too big.",
        )
        else -> source.setContactPhoto(request.address, bytes)
    }
    send(
        SyncProtocol.encodeActionResult(
            SyncProtocol.ActionResult(
                action = "set_contact_photo",
                address = request.address,
                ok = result.ok,
                code = result.code,
                message = result.message,
            ),
        ),
    )
}

private fun setContactPhotoFailedInternal(address: String): String =
    SyncProtocol.encodeActionResult(
        SyncProtocol.ActionResult(
            action = "set_contact_photo",
            address = address,
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The photo couldn't be saved on the phone.",
        ),
    )

// -- Live calls: dial + end call --------------------------------------
// The runners live in SyncEngineCalls.kt (file scope, like the
// Slice 4 ones here) — SyncEngine.kt is at the Detekt function
// limit, so the call runners moved out to keep the pair together.

// -- Slice 4: attachment bytes (file scope, not class members: these
// runners touch no engine state beyond the source and the send lambda,
// and the class is at the Detekt function limit) ----------------------

private suspend fun runAttachmentRequest(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.AttachmentRequest,
    supportsVaultConversations: Boolean,
) {
    val attachmentId = request.attachmentId.toLongOrNull()
    val messageId = request.messageId.toLongOrNull()
    if (attachmentId == null || messageId == null) {
        // An unparseable id is not a known attachment — same
        // answer as a missing one, so ids can't be probed.
        send(
            attachmentError(
                request.attachmentId,
                SyncProtocol.AttachmentError.UNKNOWN_ATTACHMENT,
                "This attachment couldn't be found.",
            ),
        )
        return
    }
    if (!supportsVaultConversations) {
        // Vault conversation sync — a Vault message's
        // attachment bytes are unknown to a non-declaring
        // session, same answer as a missing attachment.
        val conversationId = runCatching {
            source.conversationIdForMessage(messageId)
        }.getOrNull()
        val blocked = conversationId != null &&
            runCatching { source.isVaultConversation(conversationId) }
                .getOrDefault(true)
        if (blocked) {
            send(
                attachmentError(
                    request.attachmentId,
                    SyncProtocol.AttachmentError.UNKNOWN_ATTACHMENT,
                    "This attachment couldn't be found.",
                ),
            )
            return
        }
    }
    when (val opened = source.openAttachment(attachmentId, messageId)) {
        AttachmentOpenResult.Unknown -> send(
            attachmentError(
                request.attachmentId,
                SyncProtocol.AttachmentError.UNKNOWN_ATTACHMENT,
                "This attachment couldn't be found.",
            ),
        )
        AttachmentOpenResult.Unreadable -> send(
            attachmentError(
                request.attachmentId,
                SyncProtocol.AttachmentError.ATTACHMENT_UNREADABLE,
                "This photo couldn't be read on the phone.",
            ),
        )
        is AttachmentOpenResult.Opened ->
            streamAttachment(request.attachmentId, opened.data, send)
    }
}

/**
 * Streams one attachment in 64 KiB chunks, hashing incrementally
 * — one read pass, no extra round trip. The final chunk carries
 * the digest + the actual byte count; the desktop verifies both
 * before the file enters its cache. A failure mid-stream answers
 * `attachment_error` (the desktop discards the partial bytes);
 * the socket stays up. The stream is always closed, including on
 * cancellation (session end).
 */
/** Shared with [NoteSyncEngine]: the note download streams through the same chunker. */
internal suspend fun streamAttachment(
    attachmentId: String,
    data: AttachmentData,
    send: suspend (String) -> Unit,
) {
    if (data.sizeBytes > SyncProtocol.MAX_ATTACHMENT_DOWNLOAD_BYTES) {
        runCatching { data.stream.close() }
        send(
            attachmentError(
                attachmentId,
                SyncProtocol.AttachmentError.ATTACHMENT_TOO_LARGE,
                "This file is too big to download.",
            ),
        )
        return
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(SyncProtocol.ATTACHMENT_CHUNK_BYTES)
    var offset = 0L
    try {
        withContext(Dispatchers.IO) {
            while (true) {
                val read = readChunk(data.stream, buffer)
                // A short read is the end of the stream — and a
                // file whose size is an exact multiple of the
                // chunk size ends with one empty final chunk
                // (the read after the last full chunk returns 0).
                val isFinal = read < buffer.size
                if (read > 0) {
                    digest.update(buffer, 0, read)
                    offset += read
                    if (offset > SyncProtocol.MAX_ATTACHMENT_DOWNLOAD_BYTES) {
                        // The row claimed a small file but the
                        // stream keeps going — stop, don't stream
                        // gigabytes. The desktop discards the
                        // partial bytes on the error frame.
                        send(
                            attachmentError(
                                attachmentId,
                                SyncProtocol.AttachmentError.ATTACHMENT_TOO_LARGE,
                                "This file is too big to download.",
                            ),
                        )
                        return@withContext
                    }
                }
                send(
                    SyncProtocol.encodeAttachmentChunk(
                        SyncProtocol.AttachmentChunk(
                            attachmentId = attachmentId,
                            offset = offset - read,
                            dataBase64Url = base64Url(buffer, read),
                            isFinal = isFinal,
                            sha256 = if (isFinal) digest.digest().toHex() else null,
                            sizeBytes = if (isFinal) offset else null,
                        ),
                    ),
                )
                if (isFinal) break
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "SyncEngine: attachment stream failed")
        runCatching {
            send(
                attachmentError(
                    attachmentId,
                    SyncProtocol.AttachmentError.ATTACHMENT_UNREADABLE,
                    "This photo couldn't be read on the phone.",
                ),
            )
        }
    } finally {
        runCatching { data.stream.close() }
    }
}

/** Fills [buffer] from [stream] (one `read` may return short); returns the bytes read, 0 at end of stream. */
private fun readChunk(stream: InputStream, buffer: ByteArray): Int {
    var filled = 0
    while (filled < buffer.size) {
        val read = stream.read(buffer, filled, buffer.size - filled)
        if (read == -1) break
        filled += read
    }
    return filled
}

/** Base64url, no padding — the wire's chunk encoding. Only the first [length] bytes are encoded. */
private fun base64Url(bytes: ByteArray, length: Int): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(length))

private suspend fun runUploadStart(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.AttachmentUploadStart,
) {
    when (
        val result = source.beginUpload(
            request.clientMessageId,
            request.index,
            request.mimeType,
            request.fileName,
            request.sizeBytes,
            request.sha256,
            request.kind,
        )
    ) {
        UploadResult.Ok -> send(
            SyncProtocol.encodeAttachmentUploadReady(
                SyncProtocol.AttachmentUploadReady(request.clientMessageId, request.index),
            ),
        )
        is UploadResult.Failed -> send(
            uploadError(request.clientMessageId, request.index, result.code, result.message),
        )
    }
}

private suspend fun runUploadChunk(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.AttachmentUploadChunk,
) {
    val bytes = runCatching {
        Base64.getUrlDecoder().decode(QrPairing.padBase64(request.dataBase64Url))
    }.getOrNull()
    if (bytes == null) {
        send(
            uploadError(
                request.clientMessageId,
                request.index,
                SyncProtocol.AttachmentUploadError.INTERNAL,
                "This file couldn't be uploaded.",
            ),
        )
        return
    }
    when (
        val result = source.appendUploadChunk(
            request.clientMessageId,
            request.index,
            request.offset,
            bytes,
            request.isFinal,
        )
    ) {
        UploadResult.Ok -> {
            if (request.isFinal) {
                send(
                    SyncProtocol.encodeAttachmentUploadDone(
                        SyncProtocol.AttachmentUploadDone(request.clientMessageId, request.index),
                    ),
                )
            }
        }
        is UploadResult.Failed -> send(
            uploadError(request.clientMessageId, request.index, result.code, result.message),
        )
    }
}

/** Shared with [NoteSyncEngine]: the note download answers the same errors. */
internal fun attachmentError(attachmentId: String, code: String, message: String): String =
    SyncProtocol.encodeAttachmentError(
        SyncProtocol.AttachmentError(attachmentId, code, message),
    )

private fun attachmentErrorInternal(attachmentId: String): String =
    attachmentError(
        attachmentId,
        SyncProtocol.AttachmentError.INTERNAL,
        "This attachment couldn't be downloaded.",
    )

private fun uploadError(clientMessageId: String, index: Int, code: String, message: String): String =
    SyncProtocol.encodeAttachmentUploadError(
        SyncProtocol.AttachmentUploadError(clientMessageId, index, code, message),
    )

// -- Slice 5: contact sync (file scope, like the Slice 4 runners:
// the runners touch no engine state beyond the source and the send
// lambda, and the class is at the Detekt function limit) -------------

/**
 * Reads the contact snapshot, or the `contacts_error` that explains
 * why it can't be read. A contacts failure is never a stream
 * failure: the caller sends the error frame and proceeds with
 * message sync. Debug logging here is counts only — contact names
 * and numbers never reach the log.
 */
private suspend fun readContacts(source: SyncMessageSource): ContactsRead {
    return when (source.contactsReadiness()) {
        ContactReadiness.NoContactsPermission -> ContactsRead.Error(
            SyncProtocol.ContactsError.HUB_NO_CONTACTS_ACCESS,
            NO_CONTACTS_ACCESS_MESSAGE,
        )
        ContactReadiness.Ready -> try {
            ContactsRead.Ok(source.contacts())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            // The permission was revoked between the readiness check
            // and the read — same answer as never having it.
            Timber.d(e, "SyncEngine: contacts read refused")
            ContactsRead.Error(
                SyncProtocol.ContactsError.HUB_NO_CONTACTS_ACCESS,
                NO_CONTACTS_ACCESS_MESSAGE,
            )
        } catch (t: Throwable) {
            Timber.w(t, "SyncEngine: contacts read failed")
            ContactsRead.Error(
                SyncProtocol.ContactsError.INTERNAL,
                CONTACTS_INTERNAL_MESSAGE,
            )
        }
    }
}

/** What [readContacts] found: the snapshot, or the error that replaces it. */
private sealed interface ContactsRead {
    data class Ok(val contacts: List<SyncedContact>) : ContactsRead
    data class Error(val code: String, val message: String) : ContactsRead
}

/** Runs one `contacts_request`: the full snapshot, or `contacts_error`. */
private suspend fun runContactsRequest(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
) {
    when (val read = readContacts(source)) {
        is ContactsRead.Ok -> streamContacts(send, read.contacts)
        is ContactsRead.Error -> send(contactsError(read.code, read.message))
    }
}

/**
 * Streams the contact snapshot in batches of 100, display-name
 * order. The last batch carries `has_more: false` — that is the
 * desktop's prune signal (it deletes local numbers absent from the
 * snapshot). An empty snapshot still sends one empty batch, so the
 * desktop prunes everything and knows the snapshot is complete.
 */
private suspend fun streamContacts(
    send: suspend (String) -> Unit,
    contacts: List<SyncedContact>,
) {
    Timber.d("SyncEngine: streaming %d contacts", contacts.size)
    if (contacts.isEmpty()) {
        send(
            SyncProtocol.encodeContacts(
                SyncProtocol.Contacts(contacts = emptyList(), hasMore = false),
            ),
        )
        return
    }
    val batches = contacts.chunked(SyncEngine.CONTACT_BATCH_SIZE)
    batches.forEachIndexed { index, batch ->
        send(
            SyncProtocol.encodeContacts(
                SyncProtocol.Contacts(
                    contacts = batch,
                    hasMore = index < batches.lastIndex,
                ),
            ),
        )
    }
}

/**
 * Runs one `avatar_request`: the photo streams through the Slice 4
 * chunk sender under the `avatar:<number>` id — no membership guard
 * (there is no message and no vault concept for contacts). No
 * contact, no photo, or an unreadable stream all answer
 * `unknown_attachment`: one code for all three, and the paired
 * desktop already knows `has_photo` from the CONTACT payload, so
 * the error reveals nothing new.
 */
private suspend fun runAvatarRequest(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    request: SyncProtocol.AvatarRequest,
) {
    val id = avatarId(request.address)
    when (val opened = source.openAvatar(request.address)) {
        AvatarOpenResult.Unknown -> send(
            attachmentError(
                id,
                SyncProtocol.AttachmentError.UNKNOWN_ATTACHMENT,
                "This photo couldn't be found.",
            ),
        )
        is AvatarOpenResult.Opened -> streamAttachment(
            id,
            AttachmentData(sizeBytes = UNKNOWN_STREAM_SIZE, stream = opened.stream),
            send,
        )
    }
}

/** The chunk id for an avatar download: `avatar:<normalized-number>`. */
private fun avatarId(address: String): String = "avatar:$address"

/**
 * The size of a stream whose length is unknown up front (avatar
 * photo streams — the provider gives no length). The chunk sender
 * caps the stream while reading, and the final chunk carries the
 * actual byte count.
 */
private const val UNKNOWN_STREAM_SIZE = -1L

/** The `contacts_error` message when the phone lacks contacts permission (the spec's words). */
private const val NO_CONTACTS_ACCESS_MESSAGE =
    "Relay on the phone needs contacts permission to sync names and photos."

/** The `contacts_error` message for anything else — generic, never a stack trace. */
private const val CONTACTS_INTERNAL_MESSAGE = "Contacts couldn't be synced right now."

private fun contactsError(code: String, message: String): String =
    SyncProtocol.encodeContactsError(
        SyncProtocol.ContactsError(code, message),
    )

private fun contactsErrorInternal(): String =
    contactsError(
        SyncProtocol.ContactsError.INTERNAL,
        CONTACTS_INTERNAL_MESSAGE,
    )
