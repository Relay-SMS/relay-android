/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.core.ext.asEvents
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.ext.oneShotEvents
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.sms.SmsSegmentCounter
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.data.voice.VoiceRecorder
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.diagnostics.ThreadOpenTrace
import com.relay.sms.direct.sendDirectTransferCancel
import com.relay.sms.domain.clientmode.MessageDeleteScope
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.licensing.VaultAccessPolicy
import com.relay.sms.domain.mms.chunkedTransferMessageId
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageWindowSpec
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.repository.ContactPhotoWriteResult
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.repository.SetReactionResult
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.ExportConversationPdfUseCase
import com.relay.sms.domain.usecase.MarkConversationReadUseCase
import com.relay.sms.domain.usecase.RetrySendUseCase
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.domain.usecase.SendReactionUseCase
import com.relay.sms.domain.usecase.SendVoiceMmsUseCase
import com.relay.sms.e2e.DisappearingSettingManager
import com.relay.sms.e2e.E2eMemberLabel
import com.relay.sms.e2e.E2eNoticeUi
import com.relay.sms.e2e.E2eThreadEntryPoint
import com.relay.sms.e2e.E2eWireFormat
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.HandshakeChannel
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.e2e.PlainReason
import com.relay.sms.e2e.PresenceEntryPoint
import com.relay.sms.e2e.PresenceManager
import com.relay.sms.e2e.PresencePolicy
import com.relay.sms.e2e.PresenceSender
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceState
import com.relay.sms.e2e.ReadReceiptPolicy
import com.relay.sms.e2e.SignalGatePolicy
import com.relay.sms.e2e.TypingIndicatorPolicy
import com.relay.sms.e2e.TypingIndicatorSender
import com.relay.sms.sync.MessageMutationEntryPoint
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.client.ClientActionSenderEntryPoint
import com.relay.sms.sync.client.ClientDirectStateEntryPoint
import com.relay.sms.sync.client.ClientPresenceSender
import com.relay.sms.sync.client.ClientPresenceSenderEntryPoint
import com.relay.sms.sync.client.ClientSendManagerEntryPoint
import com.relay.sms.sync.client.ClientSyncEngineEntryPoint
import com.relay.sms.sync.client.ClientTypingSender
import com.relay.sms.sync.client.ClientTypingSenderEntryPoint
import com.relay.sms.system.notifications.ActiveConversationTracker
import com.relay.sms.system.sync.ContactPhotoWriteBack
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject

@HiltViewModel
class ThreadViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repo: ConversationRepository,
    private val envoyer: EnvoyerMessageUseCase,
    private val sendVoiceMms: SendVoiceMmsUseCase,
    private val retrySend: RetrySendUseCase,
    private val markRead: MarkConversationReadUseCase,
    private val segCounter: SmsSegmentCounter,
    private val exportPdf: ExportConversationPdfUseCase,
    private val voiceRecorder: VoiceRecorder,
    private val playbackController: VoicePlaybackController,
    private val settings: SettingsRepository,
    private val blockNumber: com.relay.sms.domain.usecase.BlockNumberUseCase,
    private val toggleConvState: com.relay.sms.domain.usecase.ToggleConversationStateUseCase,
    private val contactRepo: com.relay.sms.domain.repository.ContactRepository,
    private val sendReaction: SendReactionUseCase,
    // v1.15.1 — Schedule a SMS for later via WorkManager (infra existait avant, UI nouvelle).
    private val scheduleMessage: com.relay.sms.domain.usecase.ScheduleMessageUseCase,
    // Round 62 — delayed sending: cancelling a send inside its delay
    // window cancels the scheduled row it rides on (same use case as
    // Settings → Scheduled messages).
    private val cancelScheduled: com.relay.sms.domain.usecase.CancelScheduledMessageUseCase,
    private val incomingShare: com.relay.sms.system.share.IncomingShareHolder,
    private val activeConversationTracker: ActiveConversationTracker,
    @ApplicationContext private val context: android.content.Context,
    @com.relay.sms.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher,
    // v1.12.0 — overflow "Déplacer vers le coffre" : on a besoin du flag
    // PanicDecoy pour gater l'item (cohérence avec masquage liste +
    // Settings + filtre nav AppRoot). En decoy, l'item NE DOIT PAS
    // apparaître (l'agresseur ne doit pas savoir qu'un coffre existe).
    private val appLock: com.relay.sms.security.AppLockManager,
    /**
     * Round 74 — the peer profiles pushed by other Relay users,
     * for the thread header / Details panel's pushed-name /
     * pushed-avatar fallback (see [UiState.peerDisplayName]).
     * Nullable with a null default: Hilt provides it in
     * production; the existing tests keep compiling untouched
     * (a null store means no pushed profile ever shows — a
     * display-only miss). Client mode: the hub forwards peer
     * profiles over the link, so a linked device's store fills
     * from the `peer_profiles` frames.
     */
    private val peerProfileStore: com.relay.sms.data.local.datastore.PeerProfileStore? = null,
) : ViewModel() {

    /** Live playback state, surfaced for the composer's preview UI. */
    val playbackState: StateFlow<VoicePlaybackController.PlaybackState> get() = playbackController.state

    /**
     * Round 12 — the user's most recently used reaction emojis, most recent
     * first, for the quick-reaction bar on a bubble tap. Empty until the
     * first reaction is sent; the bar falls back to its defaults then.
     *
     * The store is built from the injected application context, not a
     * constructor parameter: the constructor is at the Detekt 20-parameter
     * limit, and the `preferencesDataStore` delegate is a singleton per
     * name, so this shares the same file as any injected instance would.
     */
    private val recentReactionsStore =
        com.relay.sms.data.local.datastore.RecentReactionsStore(context)

    /**
     * Sender retention for chunked transfers (missing-chunk
     * re-send / same-transfer retry), built from the context
     * like [recentReactionsStore] — the constructor is at the
     * Detekt parameter limit. The store serializes on a shared
     * lock, so this instance and the responder's injected
     * singleton cannot race each other.
     */
    // Lazy: constructing it reads context.filesDir, which unit
    // tests mock as null — eager construction NPEs every
    // ThreadViewModel test that never sends chunked media.
    private val chunkRetainedStore by lazy {
        com.relay.sms.e2e.E2eChunkRetainedStore(context)
    }

    /**
     * Cancelled-transfer tombstones, built from the context
     * like [chunkRetainedStore]: the dispatch loops below check
     * it between chunk sends, so cancelling a sending card
     * stops the remaining chunks even though the loop itself
     * runs NonCancellable.
     */
    private val hdCancelStore by lazy {
        // The injected singleton where Hilt can serve it, so the
        // card, recovery and responder all read the same
        // in-memory tombstones; a context-built store (same
        // file) in JVM tests.
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.sync.ChunkRecoveryEntryPoint::class.java,
            ).hdTransferCancelStore()
        }.getOrElse { com.relay.sms.e2e.HdTransferCancelStore(context) }
    }

    /**
     * Carrier episode store, built from the context like
     * [hdCancelStore]. User HD/media sends are never gated by
     * it; chunk loops only stop when a fresh notice arrives
     * mid-dispatch, and automatic signals consult its pause.
     * The store re-reads its file on change, so this instance
     * sees the receiver's writes.
     */
    private val carrierBlockStore by lazy {
        com.relay.sms.system.carrier.CarrierBlockStore(context)
    }

    val recentReactions: StateFlow<List<String>> = recentReactionsStore.flow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    private val conversationId: Long = checkNotNull(savedStateHandle["conversationId"])
    private val focusMessageId: Long = savedStateHandle["focusMessageId"] ?: 0L

    /**
     * Feedback round 6 — one-shot mark-read state (see [scheduleDeferredMarkRead]
     * / [markReadNow]). `readMarked` is set once the write has actually run;
     * `deferredMarkReadJob` holds the pending delayed job so leaving the thread
     * early can cancel it and mark read immediately instead.
     *
     * Round 62 (item 16) — the "one-shot" is per VISIBILITY EPISODE, not per
     * ViewModel lifetime: [onVisibilityChanged] re-arms it on every return
     * to the thread. Without the re-arm, a notification posted while the
     * thread was stopped (screen off, another app, split-screen tap-away)
     * was never cancelled — returning to the same thread instance neither
     * re-ran the deferred job (`readMarked` already true) nor marked on
     * leave ([markReadNow] no-ops on it too) — so it sat in the shade even
     * after the user read the message and replied.
     */
    private var readMarked = false
    private var deferredMarkReadJob: Job? = null

    /**
     * Round 62 — clears the delayed-send banner at fire time (see
     * [sendDelayed]). Cancelled when the send is cancelled
     * ([cancelDelayedSend]) or replaced by a newer delayed send.
     */
    private var delayedSendClearJob: Job? = null

    /**
     * Round 62 — typing indicators (send side): whether a START
     * packet is currently out for this thread, the heartbeat job
     * refreshing it, and when the last START went out (the
     * heartbeat policy reads it). Round 71 — [typingLastKeystrokeAtMs]
     * is when the last real keystroke landed, so the client-mode
     * heartbeat can STOP the signal after 5 s of idle instead of
     * heartbeating forever while a non-empty draft sits untouched
     * (hub mode never reads it). [typingStartPendingJob] is the
     * delayed SMS START counting down its sustained-typing
     * window ([TypingIndicatorPolicy.SMS_START_DELAY_MS]): while
     * it runs no packet is out yet, and emptying / sending /
     * leaving cancels it so a quick reply costs no typing SMS.
     * All five are touched only from [onTypingDraftChanged] /
     * [stopTyping] / [armTypingHeartbeat].
     */
    private var typingActive = false
    private var typingStartPendingJob: Job? = null
    private var typingHeartbeatJob: Job? = null
    private var typingLastSentAtMs: Long = 0L
    private var typingLastKeystrokeAtMs: Long = 0L

    /**
     * Round 67 — last active / presence (send side): whether a
     * VIEWING packet is currently out for this thread, the
     * heartbeat job refreshing it, and when the last VIEWING
     * went out (the heartbeat policy reads it). All three are
     * touched only from [startPresence] / [stopPresence] /
     * [armPresenceHeartbeat]. [threadVisible] is the visibility
     * episode ([onVisibilityChanged]): the session can establish
     * after the thread opened, so the peer-state observer starts
     * presence on the ENCRYPTED flip only while visible.
     */
    private var presenceActive = false

    // Flap-grace STOPs are held by the singleton senders
    // (2026-12-18), not here: leaving pops this ViewModel,
    // and a grace held here died with it.

    // Gate-restart (2026-12-14): a VIEWING refused by the
    // carrier cooldown (or a transient send failure) left
    // [presenceActive] false with nothing armed to retry —
    // presence stayed silent for the whole viewing episode
    // even after the gate lifted, until the thread was left
    // and re-entered. This job retries once the cooldown
    // ends (or after a short delay for a transient failure)
    // while the thread stays visible.
    private var presenceRetryJob: Job? = null

    // Last settings-gate verdict (presence toggle on and
    // Carrier-safe off), for the settings collector's
    // gated -> allowed transition restart. Null until the
    // first snapshot: the visibility/conversation triggers
    // own the initial start, so a pre-hydration default
    // snapshot never starts presence on its own.
    private var presenceSettingsGateAllowed: Boolean? = null
    private var presenceLastSentAtMs: Long = 0L

    // Signal gate diagnostics (2026-12-14): the last logged
    // verdict per signal, so the diagnostics ring records a
    // refusal once per reason change instead of once per
    // trigger (the conversation row re-emits per message and
    // every emission re-calls [startPresence]).
    private var lastPresenceSignalReason: SignalGatePolicy.Reason? = null
    private var lastTypingSignalReason: SignalGatePolicy.Reason? = null

    // Typing retry (2026-12-14): a START refused by the
    // carrier cooldown / a transient failure armed nothing —
    // presence got a bounded retry, typing only retried on
    // the NEXT keystroke, so a draft typed during the pause
    // and then left sitting never signalled. One bounded
    // retry, mirroring [presenceRetryJob].
    private var typingRetryJob: Job? = null

    /**
     * The thread diagnostics ring, built from the context
     * like [carrierBlockStore]. [ThreadOpenDiagnostics.append]
     * reads the toggle live and no-ops while off, so signal
     * verdicts land only when Kristin turned diagnostics on.
     */
    private val signalDiagnostics by lazy {
        runCatching { ThreadOpenDiagnostics(context) }.getOrNull()
    }

    // Episode start, for the no-response heartbeat backoff
    // (PresencePolicy.heartbeatIntervalMs).
    private var presenceEpisodeStartedAtMs: Long = 0L
    private var threadVisible = false

    // Bottom/scrolled presence (2026-12-19): the screen
    // reports its distance from the bottom; within two
    // viewport heights still counts as bottom (leeway), and
    // bottom<->scrolled transitions debounce ~2 s so a quick
    // scroll up and back sends nothing. [committedBottom] is
    // the state the peer was last told; [rawWithinBottomLeeway]
    // is where the reader actually is. The read claim freezes
    // when the reader leaves the leeway ([frozenReadUpToMs]):
    // messages arriving while scrolled beyond it are not
    // claimed until the reader returns to the bottom.
    private var rawWithinBottomLeeway = true
    private var committedBottom = true
    private var bottomSeenThisEpisode = false
    private var bottomTransitionJob: Job? = null
    private var frozenReadUpToMs: Long = 0L
    private var frozenE2eMessageId: String? = null

    /**
     * Round 68 — read receipts (send side): the "read up to"
     * watermark of the last receipt that went out for this
     * thread. A receipt only goes out when the new watermark is
     * HIGHER — opening the thread with nothing new to report
     * sends nothing, and a lost packet is retried by the next
     * mark-read episode with a newer watermark. Touched only
     * from [maybeSendReadReceipt].
     */
    private var readReceiptLastSentUpToMs: Long = 0L

    /**
     * v1.26.1 (audit H1, suite de revue) — `true` quand le Coffre s'est refermé alors que ce fil
     * lui appartient. L'écran ressort du fil plutôt que d'afficher un écran vide dont l'envoi
     * échoue en silence. Voir [ConversationRepository.observeVaultHidden].
     *
     * Valeur initiale `false` : ici, le repli signifie « ne pas naviguer », ce qui ne dévoile
     * rien — le masquage du contenu, lui, est assuré par les flux de données eux-mêmes. C'est
     * le sens sûr pour ce drapeau-ci.
     */
    val vaultHidden: StateFlow<Boolean> = repo.observeVaultHidden(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    /**
     * Fresh hidden-state read for the resume-time exit decision.
     * [vaultHidden] can replay a retained `true` on return from an
     * external viewer before its upstream recomputes against the
     * live Vault session; this re-reads the repository flow so a
     * session that is still open keeps the user in this thread.
     */
    suspend fun isVaultStillHidden(): Boolean =
        repo.observeVaultHidden(conversationId).first()

    /**
     * Size of the loaded window. Raising it widens the query in place and the repository
     * re-subscribes via `flatMapLatest`. It starts at [INITIAL_WINDOW_SIZE], not [PAGE_SIZE]:
     * the first paint composes and lays out the whole window before jumping to its bottom,
     * so opening a long conversation with a 200-message window is what made it feel slow.
     *
     * The scroll position is **not** preserved by Compose alone: its key-based re-anchoring only
     * covers roughly 130 items around the first visible one, and [PAGE_SIZE] is 200. `ThreadScreen`
     * therefore captures the anchor message and its offset before growing the window, and restores
     * the position itself once the wider window lands.
     *
     * Feedback round 5 — this is the TAIL size only now: the loaded window is
     * described by [windowSpec], which swaps the tail for a window ending at a
     * search match when the user jumps to old history.
     */
    private val tailLimit = MutableStateFlow(INITIAL_WINDOW_SIZE)

    /**
     * Feedback round 5 — the message a jump anchored the window on
     * (`null` = the default tail window). Set by [jumpToMessage] (search
     * matches and the pinned-message banner share it), cleared by
     * [clearWindowAnchor] when the search closes or the user goes back to
     * the latest messages.
     */
    private val windowAnchor = MutableStateFlow<WindowAnchor?>(null)

    /** Feedback round 5 — whether the window is currently anchored on a jumped-to message. */
    val isWindowAnchored: StateFlow<Boolean> = windowAnchor
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    private val windowSpec: Flow<MessageWindowSpec> =
        combine(tailLimit, windowAnchor) { limit, anchor ->
            if (anchor == null) {
                MessageWindowSpec.Tail(limit)
            } else {
                MessageWindowSpec.Around(
                    anchor.messageId,
                    anchor.date,
                    olderLimit = limit,
                    newerLimit = anchor.newerLimit,
                )
            }
        }

    /**
     * The window size a user-started "load older" is waiting for,
     * or null when no pagination load is in flight. This — not a
     * size/`hasMore` derivation on every window emission — is what
     * raises the "Loading messages" pill: a live update (an
     * incoming HD chunk, sticker/pack part, group message) has no
     * pending limit and can never flash the pill. See
     * [loadingOlderAfterWindow].
     */
    private var pendingOlderLimit: Int? = null

    /** Newer-side count a user-started "load newer" waits for. */
    private var pendingNewerCount: Int? = null

    /**
     * Loads one more page of NEWER messages below an anchored jump
     * window (search/pin/quote landing). No-op on the tail window,
     * which already ends at the newest message, and when the
     * anchored window has reached the thread's end. The widened
     * rows land below the reading position in the reversed list,
     * so no scroll anchor is captured or restored.
     */
    fun loadNewer() {
        if (!_state.value.hasMoreNewerMessages || _state.value.isLoadingNewer) return
        val anchorId = windowAnchor.value?.messageId ?: return
        val loadedNewer = _state.value.messages
            .indexOfFirst { it.id == anchorId }
            .takeIf { it >= 0 }
            ?.let { _state.value.messages.size - 1 - it } ?: 0
        pendingNewerCount = loadedNewer + PAGE_SIZE
        _state.update { it.copy(isLoadingNewer = true) }
        windowAnchor.update { anchor ->
            anchor?.copy(newerLimit = anchor.newerLimit + PAGE_SIZE)
        }
    }

    /** Loads one more page of older messages. No-op when everything is already loaded. */
    fun loadOlder() {
        if (!_state.value.hasMoreMessages || _state.value.isLoadingOlder) return
        pendingOlderLimit = tailLimit.value + PAGE_SIZE
        _state.update { it.copy(isLoadingOlder = true) }
        tailLimit.update { it + PAGE_SIZE }
    }

    /**
     * Feedback round 5 — full-history thread search.
     *
     * The typed query is debounced like the conversations-list search (200 ms;
     * blank clears immediately), then the repository re-runs the SQL `LIKE`
     * over the WHOLE thread on IO; Room re-emits when the table changes, so the
     * match count stays fresh if a matching message arrives mid-search. The
     * screen maps the ids onto the loaded window ([mapThreadSearchMatches])
     * for the count, the highlight ranges and the jump targets.
     */
    private val searchQueryInput = MutableStateFlow("")

    @OptIn(FlowPreview::class)
    val threadSearchResults: StateFlow<ThreadSearchResults> = searchQueryInput
        .debounce { query -> if (query.isBlank()) 0L else THREAD_SEARCH_DEBOUNCE_MS }
        .distinctUntilChanged()
        .flatMapLatest { query ->
            if (query.isBlank()) {
                flowOf(ThreadSearchResults("", emptyList()))
            } else {
                repo.observeSearchInConversation(conversationId, query)
                    .map { ids -> ThreadSearchResults(query, ids) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), ThreadSearchResults("", emptyList()))

    /** Feedback round 5 — feeds the debounced search above; called on every keystroke. */
    fun setThreadSearchQuery(query: String) {
        searchQueryInput.value = query
    }

    /**
     * Feedback round 5 — jumps the loaded window to [messageId], a search
     * match in old history that is not in the current window. The message is
     * resolved for its date (the keyset anchor), then the window reloads
     * ending at it — the match lands at the bottom with its preceding
     * messages as context. The screen scrolls to it once it is loaded.
     */
    fun jumpToSearchMatch(messageId: Long) = jumpToMessage(messageId)

    /**
     * Feedback round 5 — the shared jump-to-message loader: resolves the
     * message for its date (the keyset anchor) and reloads the window ending
     * at it. Used by search jumps and by the pinned-message banner.
     */
    fun jumpToMessage(messageId: Long) {
        viewModelScope.launch {
            val target = runCatching { repo.findMessageById(messageId) }.getOrNull()
                ?: return@launch
            pendingOlderLimit = null
            pendingNewerCount = null
            _state.update { it.copy(isLoadingOlder = false, isLoadingNewer = false) }
            windowAnchor.value = WindowAnchor(target.id, target.date)
        }
    }

    /**
     * Feedback round 5 — back to the newest window after a jump. The screen
     * scrolls to the bottom once the tail window lands.
     */
    fun clearWindowAnchor() {
        pendingOlderLimit = null
        pendingNewerCount = null
        _state.update { it.copy(isLoadingOlder = false, isLoadingNewer = false) }
        windowAnchor.value = null
        _isPinAnchored.value = false
    }

    /**
     * Feedback round 5 — the pinned message the banner wants the list to
     * scroll to. Set by [jumpToPinnedMessage]; the screen scrolls to it once
     * it is in the loaded window, then clears it with [clearPinJumpTarget].
     */
    private val _pinJumpTarget = MutableStateFlow<Long?>(null)
    val pinJumpTarget: StateFlow<Long?> = _pinJumpTarget.asStateFlow()

    fun clearPinJumpTarget() {
        _pinJumpTarget.value = null
    }

    /**
     * Round 72 — tap-to-jump for reply quotes: the quoted
     * message the quote tap wants the list to scroll to. Set
     * by [jumpToQuotedMessage]; the screen scrolls to it once
     * it is in the loaded window, highlights it briefly, then
     * clears it with [clearQuoteJumpTarget]. The same shape as
     * [pinJumpTarget], but a transient navigation — never
     * anchored, so no "Latest" button: the scroll arrow is the
     * way back to the newest messages.
     */
    private val _quoteJumpTarget = MutableStateFlow<Long?>(null)
    val quoteJumpTarget: StateFlow<Long?> = _quoteJumpTarget.asStateFlow()

    fun clearQuoteJumpTarget() {
        _quoteJumpTarget.value = null
    }

    /**
     * Round 72 — jumps to the message a reply quote targets.
     * When it is already in the loaded window, just scroll to
     * it; otherwise load the window around it first (same
     * [jumpToMessage] loader as search and the pin) and scroll
     * once it lands. A deleted / unresolvable target is a
     * silent no-op — the quote tap does nothing, no crash, no
     * error. The window is never anchored (see
     * [quoteJumpTarget]).
     */
    fun jumpToQuotedMessage(messageId: Long) {
        if (_state.value.messages.any { it.id == messageId }) {
            _quoteJumpTarget.value = messageId
        } else {
            viewModelScope.launch {
                val target = runCatching { repo.findMessageById(messageId) }.getOrNull()
                    ?: return@launch
                pendingOlderLimit = null
                pendingNewerCount = null
                _state.update { it.copy(isLoadingOlder = false, isLoadingNewer = false) }
                windowAnchor.value = WindowAnchor(target.id, target.date)
                _quoteJumpTarget.value = messageId
            }
        }
    }

    /**
     * Feedback round 5 — whether the window is anchored because the user
     * jumped to the pinned message (as opposed to a search match). Drives
     * the "Latest" button that takes them back to the newest window.
     */
    private val _isPinAnchored = MutableStateFlow(false)
    val isPinAnchored: StateFlow<Boolean> = _isPinAnchored.asStateFlow()

    /**
     * Feedback round 5 — pins [messageId] in this conversation, or unpins
     * it when it is already the pinned message. One pin per conversation:
     * pinning another message replaces the current pin. The pin date is
     * "now" — it is what the banner shows ("Pinned · 11/3/26 at 9:41 PM").
     */
    fun togglePin(messageId: Long) {
        viewModelScope.launch {
            if (_state.value.conversation?.pinnedMessageId == messageId) {
                repo.setPinnedMessage(conversationId, null, null)
            } else {
                repo.setPinnedMessage(conversationId, messageId, System.currentTimeMillis())
            }
        }
    }

    /**
     * Feedback round 5 — jumps to the pinned message from the banner. When
     * it is already in the loaded window, just scroll to it; otherwise load
     * the window around it first (same [jumpToMessage] loader as search)
     * and scroll once it lands. The window stays anchored afterwards, so
     * the "Latest" button offers the way back to the newest messages.
     */
    fun jumpToPinnedMessage(messageId: Long) {
        if (_state.value.messages.any { it.id == messageId }) {
            _pinJumpTarget.value = messageId
        } else {
            viewModelScope.launch {
                val target = runCatching { repo.findMessageById(messageId) }.getOrNull()
                    ?: return@launch
                pendingOlderLimit = null
                pendingNewerCount = null
                _state.update { it.copy(isLoadingOlder = false, isLoadingNewer = false) }
                windowAnchor.value = WindowAnchor(target.id, target.date)
                _isPinAnchored.value = true
                _pinJumpTarget.value = messageId
            }
        }
    }

    /**
     * Feedback round 5 — id of the pinned message the [pinnedOutsideWindow]
     * copy was resolved for (`null` = nothing pinned or not resolved yet).
     * Guards [resolvePinnedMessage] so a conversation re-emission (draft
     * keystroke, read receipt) does not re-run the lookup.
     */
    private var pinnedResolveId: Long? = null

    /**
     * Feedback round 5 — resolves the pinned message for the banner fallback
     * copy. Runs only when the pinned id changes: a `null` id clears the
     * copy, a new id looks the message up once. When the lookup comes back
     * empty the message is gone (purge, resync) — the pin self-heals by
     * clearing itself instead of leaving a banner that points nowhere.
     */
    private fun resolvePinnedMessage(pinnedMessageId: Long?) {
        if (pinnedMessageId == null) {
            pinnedResolveId = null
            return
        }
        if (pinnedMessageId == pinnedResolveId) return
        pinnedResolveId = pinnedMessageId
        viewModelScope.launch {
            val resolved = runCatching { repo.findMessageById(pinnedMessageId) }.getOrNull()
            if (resolved == null) {
                repo.setPinnedMessage(conversationId, null, null)
            } else {
                _state.update { it.copy(pinnedOutsideWindow = resolved) }
            }
        }
    }

    /**
     * Resolves reply targets that are not in the loaded window, so their quote renders properly.
     *
     * Idempotent and additive: ids already resolved — or already visible in the window — are
     * skipped, so the caller can hand over the full set of missing ids on every recomposition
     * without causing a query storm. Targets that genuinely no longer exist are recorded as
     * absent by [unresolvableQuoteIds] so they are not retried forever.
     */
    fun ensureQuotedResolved(ids: Set<Long>) {
        val pending = ids - _state.value.quotedOutsideWindow.keys - unresolvableQuoteIds
        if (pending.isEmpty()) return
        viewModelScope.launch {
            val resolved = mutableMapOf<Long, Message>()
            pending.forEach { id ->
                val message = runCatching { repo.findMessageById(id) }.getOrNull()
                if (message != null) resolved[id] = message else unresolvableQuoteIds += id
            }
            if (resolved.isNotEmpty()) {
                _state.update { it.copy(quotedOutsideWindow = it.quotedOutsideWindow + resolved) }
            }
        }
    }

    /** Reply targets confirmed missing — deleted or purged. Prevents endless re-lookups. */
    private val unresolvableQuoteIds = mutableSetOf<Long>()

    /**
     * Voice composer state machine:
     *   Idle      → no recording, normal text composer
     *   Recording → microphone is live, [elapsedMs]/[amplitude] update every 100 ms
     *   Reviewing → recording finished, user can play it back and Send or Discard
     */
    sealed interface VoiceState {
        data object Idle : VoiceState
        data class Recording(val elapsedMs: Long, val amplitude: Int) : VoiceState
        data class Reviewing(
            val file: File,
            val durationMs: Long,
            val sizeBytes: Long,
            val mimeType: String,
        ) : VoiceState
    }

    /**
     * v1.6.1 (audit QUAL-17) — `@Stable` indique au compilateur Compose que les écritures
     * sur les propriétés `val` de la data class sont observables via le moteur de runtime
     * (StateFlow chez nous). Sans cette annotation, Compose marque la classe `unstable` et
     * recompose tout sous-arbre qui la lit dès qu'un parent change. Avec 14 champs ici,
     * le gain est significatif sur l'animation/scroll des bulles.
     */
    @androidx.compose.runtime.Stable
    data class UiState(
        val isLoading: Boolean = true,
        val conversation: Conversation? = null,
        val messages: List<Message> = emptyList(),
        val draft: String = "",
        val segments: SmsSegmentCounter.Stats = SmsSegmentCounter.Stats(0, 0, 0, false),
        val isExporting: Boolean = false,
        /**
         * v1.28.4 — noms de contact des expéditeurs, par adresse brute de message : c'est le nom
         * que chaque bulle reçue d'un GROUPE affiche. Inutilisé pour une conversation ordinaire.
         */
        val memberNames: Map<String, String> = emptyMap(),
        /**
         * Round 33 — group member contact photos (`PHOTO_THUMBNAIL_URI`),
         * by raw address: the details panel's Members rows and the
         * group header's overlapping minis show real photos, falling
         * back to initials when a member has none. Empty for 1:1
         * threads — the header uses [contactPhotoUri] there.
         */
        val memberPhotos: Map<String, String> = emptyMap(),
        val draftSeeded: Boolean = false,
        val hasContact: Boolean = false,
        /**
         * Feedback round 7 — contact photo (`PHOTO_THUMBNAIL_URI`) for the
         * thread header avatar, resolved from the first address via
         * [ContactRepository.lookupByPhone] — the same lookup the main list
         * uses for its contact photos. The user-picked custom avatar
         * ([Conversation.avatarUri]) is only the fallback at the call site; groups
         * stay `null` (no single contact to show — the group glyph stays).
         */
        val contactPhotoUri: String? = null,
        /**
         * Round 43 — the best available contact photo for the
         * Details panel's 96dp header avatar, resolved from the
         * first address in the same lookup as [contactPhotoUri]:
         * the FULL-SIZE photo (`PHOTO_URI`) when the contact has
         * one, the thumbnail otherwise. The ~96px thumbnail
         * pixelates at 96dp; the thread header keeps the thumbnail
         * (small). Null for groups, like [contactPhotoUri]. The
         * fallback lives HERE, not in the panel — the panel takes
         * one photo URI (its parameter list is already at Detekt's
         * 20-parameter ceiling).
         */
        val contactPhotoLargeUri: String? = null,
        /**
         * Round 74 — the pushed display name for a 1:1 thread
         * whose peer is NOT a contact: the contact name (the
         * conversation's `displayName`) always wins — this is
         * only set when the thread has no contact name, so a
         * pushed name never overrides a contact name. The
         * thread header and the Details panel prefer it over
         * the number (see [ThreadScreen]'s title). Null for
         * groups and for peers that never pushed a name.
         */
        val peerDisplayName: String? = null,
        /**
         * The recomposed group title (joined member names under
         * the address-book toggle), set only for a group where
         * at least one member pushed a Relay name: the stored
         * `displayName` is joined from contact names only, so
         * with the toggle OFF the header kept the contact name
         * while the member photos switched to the Relay
         * avatars. The header title and the named group's
         * members line prefer it; a custom group name still
         * wins the title itself. Null for 1:1 threads and
         * groups with no pushed name (the stored title stands).
         */
        val groupDisplayName: String? = null,
        /**
         * Details action row — the 1:1 contact behind this thread
         * (null for groups/unknown): [contactId] shares the
         * provider vCard on the hub, [contactName] names the
         * generated card, [contactEmails] (primary first) drives
         * the Email action and rides the shared card.
         */
        val contactId: Long? = null,
        val contactName: String? = null,
        val contactEmails: List<String> = emptyList(),
        val messageCount: Int = 0,
        /** Older messages exist beyond the loaded window. */
        val hasMoreMessages: Boolean = false,
        /** A "load older" request is in flight. */
        val isLoadingOlder: Boolean = false,
        /** Newer messages exist below an anchored jump window. */
        val hasMoreNewerMessages: Boolean = false,
        /** A "load newer" request is in flight. */
        val isLoadingNewer: Boolean = false,
        /**
         * Reply targets that live OUTSIDE the loaded window, resolved on demand.
         *
         * Without this a reply quoting an old message would render as "message supprimé" as soon
         * as its target scrolled out of the window — telling the user their message is gone when
         * it is merely not loaded.
         */
        val quotedOutsideWindow: Map<Long, Message> = emptyMap(),
        /**
         * Feedback round 5 — the pinned message, resolved from the database
         * when it is NOT in the loaded window. The banner prefers the live
         * copy from [messages] when it is loaded (so it follows text edits);
         * this is the fallback for an old pinned message. `null` when nothing
         * is pinned, or while the resolution is still running.
         */
        val pinnedOutsideWindow: Message? = null,
        val firstMessageAt: Long? = null,
        val lastMessageAt: Long? = null,
        val voice: VoiceState = VoiceState.Idle,
        val isSendingVoice: Boolean = false,
        /**
         * v1.26.1 (audit H7) — un envoi texte ou média est en cours.
         *
         * Le chemin VOCAL avait déjà son garde (`isSendingVoice`) et son bouton remplacé par un
         * indicateur de progression ; les chemins texte et média n'en avaient AUCUN, et le bouton
         * Envoyer n'avait pas de `enabled`. Or `sendSms.invoke` suspend plusieurs dizaines de
         * millisecondes (lecture de la liste noire, insertion dans `content://sms`, transaction
         * Room) et le brouillon n'est vidé qu'APRÈS le retour : un second appui dans cette
         * fenêtre partait avec le même corps et envoyait — et facturait — un deuxième SMS.
         */
        val isSending: Boolean = false,
        /**
         * Non-null when the user tapped Send while [SendingSettings.confirmBeforeBroadcast] is on.
         * UI displays a confirm dialog with this body; [confirmPendingSend] / [cancelPendingSend]
         * resolves it.
         */
        val pendingSend: String? = null,
        /**
         * v1.28.3 (F30) — vrai quand l'utilisateur a tapé Envoyer avec des pièces jointes en
         * attente et que [SendingSettings.confirmBeforeBroadcast] est actif.
         *
         * Le réglage promettait de couvrir « tous les chemins d'envoi », et le commentaire de
         * `ThreadScreen` l'affirmait encore — mais le dialogue de confirmation des pièces
         * jointes avait été retiré en v1.3.4 au profit de la bande de staging. Or la bande
         * MONTRE ce qui est joint, elle ne demande pas s'il faut l'envoyer : l'envoi le plus
         * coûteux était devenu le seul à partir sans confirmation.
         */
        val pendingAttachmentSend: Boolean = false,
        /**
         * True when [pendingAttachmentSend] is holding a tapped
         * sticker rather than the staged composer attachments.
         * The sticker is not in [pendingAttachments] (it sends
         * alone), so the confirm dialog must not count that
         * list for it — doing so read "0 attachments will be
         * sent as a single MMS" (Kristin, 2026-12-14).
         */
        val pendingStickerSend: Boolean = false,
        /**
         * Active contextual-reply target (#8). Set by [startReply] when the user picks
         * "Répondre" from a bubble's overflow menu; the composer paints a cartouche with the
         * quoted excerpt and the next [send] call tags the outgoing row with this message's id.
         * Cleared by [cancelReply], by a successful send, or when the user switches threads.
         */
        val replyingTo: Message? = null,
        /**
         * v1.3.4 — pièces jointes stagées dans le composer (passé du dialog modal singleton
         * v1.2.1 à une liste affichée comme une bande horizontale au-dessus du champ texte).
         * L'utilisateur empile autant de PJ qu'il veut (cap par taille totale 280 KB,
         * pas par nombre), peut en retirer une via le X sur le chip, écrit éventuellement
         * du texte, puis tap Envoyer = un seul MMS multipart (texte + N PJ).
         *
         * État vide = `emptyList()`. Le composer reste fonctionnel pour les SMS texte purs.
         */
        val pendingAttachments: List<PendingAttachment> = emptyList(),
        /**
         * An oversized video being compressed for HD sending:
         * the thread shows its tile with the transfer loader and
         * a "Compressing" pill until the HD sending card takes
         * over. Null when nothing is compressing.
         */
        val compressingVideo: CompressingVideo? = null,
        /**
         * Incoming whole-file direct streams for this peer
         * (Kristin, 2026-12-31): loading tile + loader bar +
         * cancel X from BEGIN until the insert lands. Hub
         * only — a linked tablet's hub owns the channel and
         * no sync frame carries stream progress yet (named
         * parity gap, like tablet streaming sends).
         */
        val incomingDirectStreams: List<
            com.relay.sms.direct.DirectStreamProgressStore.Incoming,
            > = emptyList(),
        /**
         * Kristin 2026-12-09 — instant bubbles for media /
         * sticker sends whose real row has not landed yet (see
         * [OptimisticSend]): added in the send tap, pruned by
         * the messages flow when the real row arrives, removed
         * on failure. Oldest first.
         */
        val optimisticSends: List<OptimisticSend> = emptyList(),
        /**
         * Real-row message id -> retired optimistic tile id,
         * so the list keys the landed row with the tile's
         * item key and the swap keeps the scroll anchor
         * (see landedOptimisticKeyPairs). Bounded, newest
         * kept.
         */
        val landedOptimisticKeys: Map<Long, Long> = emptyMap(),
        /**
         * Kristin 2026-12-08 — a picked file over 64 MB waiting on
         * the large-file warning (its size in bytes), or null.
         * Proceed resumes staging it; Cancel drops it. Several
         * large picks queue: the dialog shows one at a time.
         */
        val pendingLargeAttachmentSize: Long? = null,
        /** Voice MMS staged for confirmation (toggle "Confirmer avant envoi" ON). */
        val pendingVoiceConfirm: Boolean = false,
        /**
         * v1.11.0 — Sujet 3 anti-smishing : toggle Settings exposé dans le state
         * pour gater l'application de [com.relay.sms.domain.smishing.SmishingDetector]
         * sur les bulles entrantes côté [com.relay.sms.ui.screens.thread.ThreadScreen].
         */
        val smishingDetectionEnabled: Boolean = true,
        /** Privacy toggle for link preview fetching/rendering. */
        val linkPreviewsEnabled: Boolean = true,
        /**
         * v1.11.0 audit P1 — verdicts smishing calculés côté ViewModel sur IO
         * dispatcher (ne plus bloquer le main thread dans `remember` côté
         * ThreadScreen). Clef = message.id, valeur = liste des raisons
         * détectées (vide si non-suspect ou sortant). Mis à jour quand
         * `messages` change ou que le toggle bascule.
         */
        val smishingVerdicts: Map<Long, List<com.relay.sms.domain.smishing.SmishingReason>> = emptyMap(),
        /**
         * v1.12.0 — flag PanicDecoy pour gater l'overflow item "Déplacer
         * vers le coffre" / "Sortir du coffre". En decoy, l'option ne doit
         * pas apparaître (preserve l'illusion app SMS ordinaire).
         */
        val isPanicDecoy: Boolean = false,
        /**
         * Client mode C2 — true when this device is a linked device:
         * the thread is read-only (no composer, no bubble actions
         * that write, no schedule/block/delete/rename in the menu).
         * Set from the settings collector, like
         * [smishingDetectionEnabled].
         */
        val isClientMode: Boolean = false,
        /**
         * Round 53 — the maps provider for smart actions ("Open in
         * Maps"), from the same settings snapshot as
         * [smishingDetectionEnabled]. ThreadScreen's smart-action
         * handler reads it to build the maps intent.
         */
        val mapsProvider: com.relay.sms.domain.settings.MapsProvider =
            com.relay.sms.domain.settings.MapsProvider.SYSTEM_DEFAULT,
        /**
         * Round 55 — whether the user has ever explicitly chosen a
         * maps provider (see [SmartActionSettings.mapsProviderAsked]):
         * the first-map-tap sheet shows only while this is false.
         */
        val mapsProviderAsked: Boolean = false,
        /**
         * Client mode C5 — the attachment download states for this
         * thread's bubbles, keyed by local attachment id. Empty in
         * hub mode (and before the first download starts).
         */
        val attachmentDownloads: Map<Long, com.relay.sms.sync.client.ClientDownloadState> = emptyMap(),
        /**
         * E2E — this conversation's peer state (1:1 only; groups use
         * [e2eGroupState] and this stays UNKNOWN). Observed live
         * from [com.relay.sms.e2e.E2ePeerRepository]: the
         * composer placeholder and the send icon flip the moment
         * the key exchange completes, without reopening the thread.
         */
        val e2ePeerState: E2ePeerState = E2ePeerState.UNKNOWN,
        /**
         * When the one automatic decrypt rescue went out for
         * the open incident (null = none). The rescue-failed
         * banner keys on this, never on a placeholder alone.
         */
        val e2eRescueIncidentAtMs: Long? = null,
        /** The rescue banner was dismissed for the open incident. */
        val e2eRescueBannerDismissed: Boolean = false,
        /**
         * E2E groups (round 49, design §13) — this conversation's
         * group encryption state (groups only; 1:1 threads stay on
         * the [PlainReason.NOT_A_GROUP] default). Observed live
         * from [com.relay.sms.e2e.E2eGroupStateProvider]: the
         * composer placeholder, the send icon and the
         * details-panel row flip the moment the last member's
         * exchange completes, without reopening the thread.
         */
        val e2eGroupState: GroupEncryptionState =
            GroupEncryptionState.Plain(PlainReason.NOT_A_GROUP, emptyList()),
        /** E2E — the peer was verified by comparing safety numbers. */
        val e2eVerified: Boolean = false,
        /**
         * E2E groups — each member's Details-panel encryption
         * label ([E2eMemberLabel]), keyed by the member's raw
         * conversation address, observed live from the peer rows
         * like [e2eGroupState]. Empty for 1:1 threads. A member
         * with no peer row yet reads NotChecked once the first
         * emission lands.
         */
        val e2eMemberLabels: Map<String, E2eMemberLabel> = emptyMap(),
        /**
         * Round 62 — typing indicators: the peer is typing right
         * now in this thread. Observed live from [com.relay.sms.e2e
         * .TypingIndicatorManager]: the thread shows the animated
         * bubble above the composer while this is true.
         *
         * Round 72 — this is true for a GROUP too, not 1:1 only:
         * the manager derives the typing conversation set from
         * the same (conversation, sender) store as the sender
         * map, so a group START sets this AND fills
         * [typingSenderAddresses]. The row ([ThreadTypingRow])
         * prefers the avatars whenever they resolved, so a group
         * still shows its typers' avatars beside the bubble
         * instead of the bare 1:1 bubble — the earlier comment
         * claiming this stays false for groups was wrong, and
         * the row's old branch order trusted it (round 72 group
         * typing avatars never showed).
         */
        val isPeerTyping: Boolean = false,
        /**
         * Round 65 — typing indicators in groups: the canonical
         * addresses currently typing in this thread (empty in a
         * 1:1 thread and when nobody is typing). The sender's
         * address, not a name: the names in
         * [typingSenderNames] are resolved from the same member
         * names the bubbles use.
         */
        val typingSenderAddresses: List<String> = emptyList(),
        /**
         * Round 65 — the display names for
         * [typingSenderAddresses], in the same order — "Alice is
         * typing" / "Alice, Bob are typing". A name falls back
         * to the raw address when the sender is not in the
         * thread's member names yet (the same fallback the
         * bubbles use).
         */
        val typingSenderNames: List<String> = emptyList(),
        /**
         * Round 67 — last active / presence: what the thread
         * header shows under the name on a Relay-to-Relay (1:1
         * ENCRYPTED) conversation — the peer viewing the thread
         * right now ([PeerPresence.Active]), or when they were
         * last seen ([PeerPresence.LastSeen]). [PeerPresence.None]
         * everywhere else (not encrypted, a group, or no signal
         * yet): the header keeps showing the phone number as
         * today. Observed live from [PresenceManager]
         * (see [refreshPeerPresence]). Round 72 — receiving is
         * never gated on this phone's toggle: the toggle
         * controls whether this phone SENDS presence, not
         * whether it shows the peer's.
         */
        val peerPresence: PeerPresence = PeerPresence.None,
        /**
         * Round 72 — group presence: the members of this group
         * thread with a presence signal, active members first
         * (most recently seen first within each half) — each
         * with their display name and last activity time. Empty
         * in a 1:1 thread, when the group is not encrypted, and
         * when no member has signalled yet. Observed live from
         * [PresenceManager] (see [refreshGroupPresence]); the
         * header shows WHO is active (or was last seen) from
         * this list. Group last-seen is persisted per member
         * (see [PresenceManager]), so a restart keeps the
         * last-seen half; only "Active now" is live-only.
         */
        val groupPresence: List<GroupMemberPresence> = emptyList(),
        /**
         * Round 70 — live Read from presence (Kristin's
         * read-receipt redesign, part (a)): `true` while the peer
         * is viewing this thread right now AND the read-receipts
         * toggle is on. The thread screen shows our outgoing
         * encrypted delivered messages as "Read" while this is
         * true — a display derivation only, never written to the
         * database (the durable receipt on leave is what
         * persists). `false` everywhere [peerPresence] is not
         * [PeerPresence.Active] (groups included: presence is
         * 1:1 only, so group bubbles keep showing only durable
         * group receipts) and whenever the toggle is off. Derived
         * in [refreshPeerPresence], which also re-runs when the
         * toggle flips (see the settings collector in `init`).
         */
        val peerViewingLiveRead: Boolean = false,
        /**
         * Direct extras: `true` only while this 1:1 peer's
         * WebRTC data channel is actually CONNECTED (never while
         * connecting/failed/disconnected), carrying
         * typing/presence/read. The composer placeholder reads
         * "Relay direct" while true (Kristin 2026-12-29); the
         * header carries no direct marker. A 1:1 encrypted
         * text may ride the open channel (Slice 1); media and
         * group messages still travel by SMS/MMS. Always
         * `false` in groups. In client mode it mirrors the
         * hub phone's channel (the `direct_state` sync), so a
         * linked tablet shows "Relay direct" exactly while
         * the hub is connected.
         */
        val directExtrasConnected: Boolean = false,
        /** Direct success/error output for the Details panel bottom. */
        val directDiagnosticStatus: com.relay.sms.direct.DirectExtrasManager.DiagnosticStatus? = null,
        /**
         * Relay direct groups: per-member direct state for
         * Details (raw address to status). Empty in 1:1.
         * [directExtrasConnected] in a group means EVERY
         * member connected — the composer reads Relay
         * message while partial, Relay direct only when all
         * are connected (Kristin 2027-01-01).
         */
        val groupDirectMembers:
        Map<String, com.relay.sms.direct.DirectExtrasManager.DiagnosticStatus> =
            emptyMap(),
        /**
         * E2E — this conversation's in-thread notices (activation /
         * key change), oldest first. The screen interleaves them with
         * the messages by date ([com.relay.sms.e2e.E2eThreadNotices]).
         */
        val e2eNotices: List<E2eNoticeUi> = emptyList(),
        /**
         * Round 62 — delayed sending: the scheduled send currently
         * waiting out its delay window (`null` = none). The thread
         * shows a "Sending in Xs" banner with Cancel above the
         * composer while it is set; cancelling cancels the scheduled
         * row and restores the text to the composer. A second delayed
         * send replaces the first in state — the first still fires
         * via WorkManager (it was already scheduled); only the banner
         * moves to the newest one.
         */
        val delayedSend: DelayedSend? = null,
        /**
         * Round 71 item 21 — the scheduled messages for THIS
         * conversation still waiting to go out (PENDING, this
         * conversation, `scheduledAt` ASC; the delayed-send
         * banner's row is excluded — the banner already shows
         * it). The thread renders them inline below the newest
         * message, at 50% opacity, each with a Cancel pill.
         * Observed from the scheduled-message repository
         * (vault-masked there, like the Scheduled list screen);
         * in client mode only this device's own schedules (a
         * `clientMessageId` — hub-created schedules are not
         * mirrored to a linked device, same scope as the
         * Scheduled list). Empty on JVM unit tests: the
         * entry-point resolution fails there and the observation
         * never starts.
         */
        val pendingScheduled: List<ScheduledMessage> = emptyList(),
        /**
         * E2E edit/delete — the composer edit session, or null
         * when not editing. While set, the composer shows the
         * edit text instead of [draft]; [draft],
         * [pendingAttachments] and [replyingTo] are left exactly
         * as they were (hidden, not cleared) and restored when
         * the session ends, saved or cancelled.
         */
        val editingMessage: EditingMessage? = null,
    )

    /**
     * E2E edit/delete — one composer edit session: the message
     * being edited, its body when the session opened (saving an
     * unchanged text just cancels), the current edit text, and
     * whether a save is in flight (the composer locks Save
     * then; a failure keeps the session open with the text
     * intact).
     */
    /** See [UiState.compressingVideo]: source file + encoded fraction. */
    data class CompressingVideo(
        val file: java.io.File,
        val progress: Float? = null,
        val transferId: String? = null,
        /** Whole-file direct stream: total bytes for the MB pill. */
        val streamTotalBytes: Long? = null,
        /** Stream pill/bar label kind (photo vs video). */
        val streamIsVideo: Boolean = true,
        /**
         * Newest message id when the tile appeared: a newer
         * outgoing media row is this send's real row, and the
         * tile retires in that same emission
         * ([compressingTileLanded]) instead of a separate
         * clear after it.
         */
        val baselineMaxMessageId: Long = 0L,
    )

    data class EditingMessage(
        val messageId: Long,
        val originalBody: String,
        val text: String,
        val isSaving: Boolean = false,
    )

    /**
     * Round 67 — last active / presence: the peer's activity as
     * the thread header shows it. [None] is the header's normal
     * state (phone number); [Active] is "Active now" with the
     * green dot; [LastSeen] is "Last seen …" from the last
     * activity timestamp, bucketed by [PresencePolicy
     * .lastSeenBucket] at the header.
     */
    sealed interface PeerPresence {
        /** No presence to show — the header shows the number. */
        data object None : PeerPresence

        /** The peer is viewing this thread right now. */
        data object Active : PeerPresence

        /** The peer is not viewing; last activity at [lastSeenMs]. */
        data class LastSeen(val lastSeenMs: Long) : PeerPresence
    }

    /**
     * Round 72 — one member's presence in a group thread, as
     * the header shows it: their canonical [address], display
     * [name] (the raw address when no name is known yet),
     * whether they are viewing the thread right now ([active]),
     * and their last activity timestamp ([lastSeenMs] — every
     * recorded member has one: VIEWING and STOP both stamp it).
     */
    data class GroupMemberPresence(
        /** The member's canonical address (the sender key). */
        val address: String,
        /** The display name, or the raw address as fallback. */
        val name: String,
        /** True while the member is viewing the thread. */
        val active: Boolean,
        /** The member's last VIEWING / STOP, epoch millis. */
        val lastSeenMs: Long,
        /** True while the member is viewing at the bottom. */
        val bottom: Boolean = false,
    )

    /** Staged attachment awaiting user confirmation in the composer. */
    data class PendingAttachment(
        val file: java.io.File,
        val mimeType: String,
        val displayName: String,
        val sizeBytes: Long,
        /** HD media to a Relay peer: chunk across MMS at send. */
        val chunkedMedia: Boolean = false,
        /**
         * Instant send-size estimate for a video that will
         * transcode at send (duration x target bitrate,
         * Kristin 2026-12-31 — Signal shows ~3.x MB on
         * select). Null when it sends as-is.
         */
        val estimatedSendBytes: Long? = null,
    )

    /**
     * Round 62 — a send waiting out its delay window (see
     * [UiState.delayedSend]): the scheduled row's id, the instant it
     * fires, and the text to restore to the composer if it is
     * cancelled.
     */
    data class DelayedSend(
        val id: Long,
        val fireAtMillis: Long,
        val body: String,
    )

    sealed interface Event {
        /**
         * v1.3.7 — `isError` distingue les confirmations positives (succès → snackbar slate-blue,
         * couleur de marque) des notifications d'échec (erreur → snackbar rouge `errorContainer`).
         * Default `false` pour ne casser aucun call site existant ; les sites _FAILED le passent
         * explicitement à `true`. Cf. [com.relay.sms.ui.screens.thread.ThreadScreen] qui
         * traduit ce flag en `containerColor` via [androidx.compose.material3.SnackbarVisuals].
         */
        data class ShowSnackbar(val message: String, val isError: Boolean = false) : Event
        data class PdfReady(val uri: android.net.Uri, val pages: Int) : Event
        data class SendError(val error: AppError) : Event

        /**
         * v1.28.3 (F21) — l'envoi a abouti pour une partie seulement des destinataires.
         *
         * Distinct de [SendError], qui dit « rien n'est parti ». Ici quelque chose est parti, le
         * brouillon a donc été effacé à juste titre, et c'est précisément ce qui rendait le
         * silence trompeur : l'écran se comportait exactement comme après un envoi complet.
         *
         * [blocked] est compté à part de [failed] parce que ce n'est pas une panne : l'envoi a
         * été refusé par une règle que l'utilisateur a lui-même posée, et attendre « que ça
         * repasse » ne servirait à rien.
         */
        data class PartialSend(val sent: Int, val failed: Int, val blocked: Int) : Event

        /**
         * "Mettre à jour un contact" — ouvre l'éditeur système en mode `ACTION_INSERT_OR_EDIT`
         * (sélecteur : rattacher le numéro à un contact existant, ou en créer un).
         */
        data class OpenAddContact(val rawNumber: String) : Event

        /**
         * "Modifier le contact" (round 42) — ouvre l'éditeur système sur la fiche du
         * contact existant (`ACTION_EDIT` + URI du contact), sans passer par le sélecteur.
         */
        data class OpenEditContact(val contactId: Long) : Event

        /**
         * "Créer un contact" — ouvre l'éditeur système sur une fiche vierge pré-remplie
         * (`ACTION_INSERT`), sans passer par le sélecteur de contacts existants.
         */
        data class OpenCreateContact(val rawNumber: String) : Event

        /** Launch the system dialer pre-filled with the conversation's phone number. */
        data class OpenDialer(val rawNumber: String) : Event

        /**
         * A locally picked avatar needs WRITE_CONTACTS to also land
         * on the system contact: the screen asks (accompanist) and
         * reports back via [ThreadViewModel.retryPendingPhotoWriteBack]
         * / [ThreadViewModel.onContactsWriteDenied]. The Relay-local
         * avatar is already saved either way.
         */
        data object RequestContactsWritePhoto : Event

        /**
         * Disappearing messages — the encrypted timer change was
         * refused because the peer (or a group member) cannot
         * receive it yet: the screen shows the update-needed
         * dialog. Nothing was changed locally.
         */
        data object DisappearingUpdateNeeded : Event

        /**
         * Disappearing messages — the encrypted timer change
         * could not be sent: the screen shows the failure dialog.
         * Nothing was changed locally.
         */
        data object DisappearingFailed : Event
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = oneShotEvents<Event>()
    val events: SharedFlow<Event> = _events.asEvents()

    private var recorderJob: Job? = null

    /**
     * Thread-open diagnostics trace (toggle-only, default off;
     * null while off). Begun here so +0ms is ViewModel creation.
     */
    private val openTrace = ThreadOpenTrace.begin(context, conversationId)

    /** Client mode C2 — the fetch-on-open guard (once per ViewModel, see `init`). */
    private var fetchOnOpenDone = false

    /** E2E — the probe-on-open guard (once per ViewModel, see `init`). */
    private var e2eProbeOnOpenDone = false

    /** E2E — the notice-backfill-on-open guard (once per ViewModel, see `init`). */
    private var e2eBackfillOnOpenDone = false

    /**
     * Feedback round 7 — re-resolution trigger for the header contact photo.
     * The address flow below only re-runs when the address changes, so a
     * READ_CONTACTS grant while the thread is open needs an explicit nudge —
     * same pattern as `ConversationsViewModel.contactPhotoTick`.
     */
    private val contactPhotoTick = MutableStateFlow(0)

    /** Re-resolves [UiState.contactPhotoUri] (call on resume / permission grant). */
    fun refreshContactPhoto() {
        contactPhotoTick.update { it + 1 }
    }

    /**
     * Round 57 — contact-photo write-back: a 1:1 avatar picked here
     * also lands on the system contact (same helper as the sync
     * path and the pending-photos scan, [ContactPhotoWriteBack]),
     * so it survives deleting the app. Built from the injected
     * deps — the constructor is at Detekt's 20-parameter ceiling,
     * like [recentReactionsStore] above.
     */
    private val photoWriteBack: ContactPhotoWriteBack by lazy {
        ContactPhotoWriteBack(repo, contactRepo, context, io)
    }

    /** A photo write-back waiting on the WRITE_CONTACTS answer (raw address to avatar URI). */
    private var pendingPhotoWriteBack: Pair<String, String>? = null

    /**
     * Contact-name live refresh — watches the provider-change
     * version ([contactRepo.observeContactChanges]) while the
     * thread is open. The header name itself needs no work here:
     * the mirror refresh writes the Room row and `convFlow`
     * re-emits it. What the row does NOT cover is the in-memory
     * state: the header photo (re-resolved through
     * [refreshContactPhoto], like a resume) and the cached group
     * sender names ([UiState.memberNames]), which
     * [resoudreNomsDesExpediteurs] only ever ADDED to — a renamed
     * sender kept the old name on every bubble until a new message
     * arrived. Clearing the map and re-resolving from the loaded
     * window re-reads the current names with no new message and
     * no reopen. The initial version is dropped — it is not a
     * change — and the debounce coalesces the burst one edit
     * produces.
     */
    @OptIn(FlowPreview::class)
    private fun observeContactChanges() {
        viewModelScope.launch {
            contactRepo.observeContactChanges()
                .drop(1)
                .debounce(CONTACT_CHANGE_DEBOUNCE_MS)
                .collect {
                    refreshContactPhoto()
                    _state.update { it.copy(memberNames = emptyMap()) }
                    resoudreNomsDesExpediteurs(_state.value.messages)
                }
        }
    }

    /**
     * v1.6.1 PERF-01 / v1.6.2 BUGFIX — snapshot chaud des AppSettings.
     *
     * **Bug v1.6.1** : la version précédente utilisait `stateIn(viewModelScope,
     * WhileSubscribed(5_000))` mais aucun consommateur ne collectait jamais la
     * StateFlow (lecture uniquement via `.value`). Sans collecteur actif, le flux
     * sous-jacent n'était jamais souscrit et `.value` retournait toujours la valeur
     * initiale `AppSettings()` — donc TOUS les réglages utilisateur étaient ignorés :
     * `confirmBeforeBroadcast`, `reactionEmojiOnly`,
     * `sendReactionsToRecipient`, etc. resteraient figés sur leurs valeurs DEFAULT.
     *
     * **Fix v1.6.2** : on lit directement `settings.state` (StateFlow `Eagerly`
     * hydratée par `appScope` côté [SettingsRepository]) — garantie d'être à jour
     * tout au long de la vie du processus, zero-I/O, sans race.
     */
    private val cachedSettings: StateFlow<AppSettings> get() = settings.state

    /**
     * Dynamic plain-MMS payload budget (text + attachments) from
     * the sending carrier's Android carrier config: 280 KiB
     * fallback and ceiling alike (recipient carrier is
     * unknowable; detection only sizes down). Client mode keeps the fallback — the hub
     * phone sends, and its budget is not synced to clients yet,
     * so a tablet must not size by its own SIM.
     */
    private fun carrierPayloadCapBytes(): Long =
        if (_state.value.isClientMode) {
            CARRIER_PAYLOAD_CAP_BYTES
        } else {
            com.relay.sms.data.mms.CarrierMmsLimit.payloadBudgetBytes(
                context,
                cachedSettings.value.sending.defaultSubId,
            )
        }

    /**
     * The HD-sending setting, for the GIF picker: a Klipy GIF in an
     * encrypted thread keeps its oversize MEDIUM rendition (and
     * chunks at send) only while HD sending is on; off, the
     * download walks down to an MMS-sized rendition like a plain
     * thread. Staging/dispatch re-check the setting regardless.
     */
    val chunkedHdSendingEnabled: Boolean
        get() = cachedSettings.value.sending.effectiveChunkedHdSending

    /**
     * v1.11.0 audit P1 — recompute smishing verdicts sur IO dispatcher. Le
     * calcul des regex + Levenshtein peut prendre 3-15 ms par message sur
     * low-end ; sur thread 200 messages cela bloquerait le main thread
     * pendant 600 ms à 3 s en première composition. Ici on calcule sur IO,
     * on émet une seule fois le Map résultant — la recomposition Compose
     * sur changement de StateFlow ne fait que lire un Map (O(1) par bulle).
     *
     * Optimisation cache : on PRÉSERVE les verdicts déjà calculés pour les
     * mêmes message.id si le body n'a pas changé (rare en SMS — un message
     * ne change pas son contenu). En pratique on récalcule seulement les
     * nouveaux IDs apparus dans `msgs`, ce qui rend le coût O(delta).
     */
    // v1.11.0 audit SEC-V6 — job courant annulé avant re-lancement pour
    // éviter qu'un toggle rapide ON→OFF→ON ne produise deux compute IO
    // concurrents avec un snapshot stale → Map smishingVerdicts incohérent.
    private var smishingJob: Job? = null

    private fun recomputeSmishingVerdicts(
        msgs: List<com.relay.sms.domain.model.Message>,
    ) {
        smishingJob?.cancel()
        smishingJob = viewModelScope.launch(io) {
            val previous = _state.value.smishingVerdicts
            val verdicts = msgs.asSequence()
                .filter { it.isIncoming && it.body.isNotBlank() }
                .associate { msg ->
                    val cached = previous[msg.id]
                    val reasons = cached ?: com.relay.sms.domain.smishing.SmishingDetector
                        .analyze(msg.body)
                        .takeIf { it.shouldWarn }
                        ?.reasons
                        ?: emptyList()
                    msg.id to reasons
                }
                .filterValues { it.isNotEmpty() } // ne stocke que les positifs
            _state.update { it.copy(smishingVerdicts = verdicts) }
        }
    }

    init {
        // List-search hit: open at the exact matched message
        // and flash it — same jump as tapping a reply quote
        // (window anchors around older matches).
        if (focusMessageId > 0L) jumpToQuotedMessage(focusMessageId)
        // Contact-name live refresh — a provider change while the
        // thread is open re-resolves the header photo and the
        // cached group sender names (see [observeContactChanges]).
        observeContactChanges()
        // Direct extras: mirror this peer's channel state for
        // the composer placeholder. Resolved via entry point; a
        // missing manager (JVM tests) leaves it false. Client
        // mode reads the hub-synced store instead (the
        // `direct_state` frames): the hub phone owns the
        // channel, so this device's local snapshot would read
        // "Not connected" even while the hub is connected.
        viewModelScope.launch {
            val manager = directExtrasManagerOrNull() ?: return@launch
            val hubStates = clientDirectStateStoreOrNull()?.states
                ?: kotlinx.coroutines.flow.flowOf(emptyMap())
            combine(
                manager.diagnostics,
                hubStates,
                _state.map { state ->
                    val addresses = state.conversation
                        ?.addresses?.map { it.raw }.orEmpty()
                    val isGroup = state.conversation?.isGroup == true
                    Triple(addresses, isGroup, state.isClientMode)
                }.distinctUntilChanged(),
            ) { diagnostics, hub, addressMode ->
                Triple(diagnostics, hub, addressMode)
            }
                .collect { (diagnostics, hub, addressMode) ->
                    val (addresses, isGroup, clientMode) = addressMode
                    fun statusFor(address: String) = if (clientMode) {
                        hub[address.canonicalPhone()]
                    } else {
                        diagnostics[address.canonicalPhone()]
                            ?: manager.diagnosticStatus(address)
                    }
                    val memberStatuses = if (isGroup) {
                        addresses.mapNotNull { address ->
                            statusFor(address)?.let { address to it }
                        }.toMap()
                    } else {
                        emptyMap()
                    }
                    val status = if (isGroup) {
                        null
                    } else {
                        addresses.firstOrNull()?.let { statusFor(it) }
                    }
                    // Group: Relay direct only when EVERY
                    // member is connected; partial direct
                    // rides underneath a Relay message
                    // composer (Kristin 2027-01-01).
                    val connected = if (isGroup) {
                        addresses.isNotEmpty() &&
                            addresses.all { address ->
                                memberStatuses[address]?.state ==
                                    com.relay.sms.direct.DirectExtrasPolicy
                                        .ConnectionState.CONNECTED
                            }
                    } else {
                        status?.state ==
                            com.relay.sms.direct.DirectExtrasPolicy
                                .ConnectionState.CONNECTED
                    }
                    if (_state.value.directExtrasConnected != connected ||
                        _state.value.directDiagnosticStatus != status ||
                        _state.value.groupDirectMembers != memberStatuses
                    ) {
                        _state.update {
                            it.copy(
                                directExtrasConnected = connected,
                                directDiagnosticStatus = status,
                                groupDirectMembers = memberStatuses,
                            )
                        }
                    }
                }
        }
        // Incoming direct streams: mirror the receiver's
        // progress store for this 1:1 peer so the loading
        // tile shows from BEGIN and survives re-entry.
        viewModelScope.launch {
            val store = runCatching {
                dagger.hilt.android.EntryPointAccessors.fromApplication(
                    context,
                    com.relay.sms.direct.DirectExtrasEntryPoint::class.java,
                ).directStreamProgressStore()
            }.getOrNull() ?: return@launch
            combine(
                store.incoming,
                _state.map { state ->
                    val address = state.conversation
                        ?.takeIf { !it.isGroup && it.addresses.size == 1 }
                        ?.addresses?.firstOrNull()?.raw
                    address to state.isClientMode
                }.distinctUntilChanged(),
            ) { incoming, addressMode -> incoming to addressMode }
                .collect { (incoming, addressMode) ->
                    val (address, clientMode) = addressMode
                    val mine = if (address == null || clientMode) {
                        emptyList()
                    } else {
                        incoming.filter {
                            it.address == address.canonicalPhone()
                        }
                    }
                    if (_state.value.incomingDirectStreams != mine) {
                        _state.update {
                            it.copy(incomingDirectStreams = mine)
                        }
                    }
                }
        }
        // v1.12.0 — propage `isPanicDecoy` dans le state pour gater
        // l'overflow item "Déplacer vers le coffre" côté UI.
        viewModelScope.launch {
            appLock.state.collect { lockState ->
                val inDecoy = lockState is com.relay.sms.security.AppLockManager.LockState.PanicDecoy
                if (_state.value.isPanicDecoy != inDecoy) {
                    _state.update { it.copy(isPanicDecoy = inDecoy) }
                }
            }
        }

        // v1.11.0 — Sujet 3 anti-smishing : propage le toggle Settings + RE-
        // CALCULE les verdicts pour les messages quand toggle bascule. Une
        // seule collect sur `settings.state` (hot StateFlow Eagerly), zéro
        // coût supplémentaire en lecture.
        viewModelScope.launch {
            settings.state.collect { snapshot ->
                val enabled = snapshot.security.smishingDetectionEnabled
                _state.update {
                    it.copy(
                        smishingDetectionEnabled = enabled,
                        linkPreviewsEnabled = snapshot.conversations.linkPreviewsEnabled,
                        // Client mode C2 — the thread reads its mode
                        // from the same snapshot (one collect, no
                        // extra subscription).
                        isClientMode = snapshot.mode == DeviceMode.CLIENT,
                        // Round 53 — the maps provider for smart
                        // actions, from the same snapshot.
                        mapsProvider = snapshot.smartActions.mapsProvider,
                        // Round 55 — whether the provider was ever
                        // explicitly chosen (first-map-tap sheet gate).
                        mapsProviderAsked = snapshot.smartActions.mapsProviderAsked,
                    )
                }
                // Round 70 — the read-receipts toggle feeds the
                // live-Read flag ([refreshPeerPresence]): flipping
                // it while the thread is open must show or hide
                // live Read at once, not on the next presence
                // heartbeat. A no-op when presence is unavailable
                // (JVM tests: the manager lookup fails and the
                // refresh returns early).
                refreshPeerPresence()
                // Gate-restart (2026-12-14): flipping Carrier-safe
                // off (directly, or by turning HD & Relay signals
                // back on) or the presence toggle on while this
                // thread is already open must start presence now
                // — previously nothing restarted it until the
                // thread was left and re-entered, so the peer
                // kept seeing a stale "last seen". The reverse
                // flip stops the signal at once instead of
                // waiting for the heartbeat's next gate check.
                val presenceGateAllowed = snapshot.encryption.presenceIndicators &&
                    !snapshot.sending.carrierSafeMode
                val previousPresenceGateAllowed = presenceSettingsGateAllowed
                presenceSettingsGateAllowed = presenceGateAllowed
                if (PresencePolicy.shouldRestartOnGateOpen(
                        previousPresenceGateAllowed,
                        presenceGateAllowed,
                        threadVisible,
                    )
                ) {
                    startPresence()
                } else if (PresencePolicy.shouldStopOnGateClose(
                        previousPresenceGateAllowed,
                        presenceGateAllowed,
                    )
                ) {
                    stopPresence()
                }
                // Audit P1 : recompute sur IO lorsque le toggle change.
                if (enabled) {
                    recomputeSmishingVerdicts(_state.value.messages)
                } else {
                    _state.update { it.copy(smishingVerdicts = emptyMap()) }
                }
            }
        }

        // Client mode C5 — the attachment download states for this
        // thread's bubbles (one map, keyed by local attachment id).
        // Resolved via the Hilt entry point — the constructor is at
        // the 20-parameter cap (same reason as [clientSendManager]
        // below). A missing downloader leaves the map empty: the
        // bubbles render as before.
        viewModelScope.launch {
            val downloader = runCatching { clientAttachmentDownloader() }.getOrNull() ?: return@launch
            downloader.states.collect { states ->
                _state.update { it.copy(attachmentDownloads = states) }
            }
        }

        // Audit Q3: ONE observation of the conversation row (seeds the draft on first emission
        // only — subsequent emissions don't overwrite what the user is typing).
        // v1.6.1 (audit PERF-02) — la lookup contact est séparée et déclenchée UNIQUEMENT
        // quand le numéro du destinataire change. Avant : chaque frappe clavier mettait à
        // jour le champ `draft` de la conversation → l'`onEach` se redéclenchait → query
        // ContentProvider Contacts sur chaque frappe (jusqu'à 30 ms par lookup en cache miss).
        val convFlow = repo.observeOne(conversationId)
        convFlow.onEach { conv ->
            openTrace?.markConversationRow()
            _state.update { st ->
                // v1.6.1 (audit QUAL-06) — `conv?.draft.orEmpty()` au lieu de
                // `conv!!.draft.orEmpty()`. Si `seededDraft = true` alors `conv.draft`
                // est non-vide donc `conv != null` ; mais le compilateur ne capture pas
                // l'invariante à travers deux variables séparées. `?.` produit le même
                // résultat ("" si null) sans risque NPE si un refactor casse l'invariante.
                val seededDraft = !st.draftSeeded && !conv?.draft.isNullOrEmpty()
                val draft = if (seededDraft) conv?.draft.orEmpty() else st.draft
                st.copy(
                    conversation = conv,
                    draft = draft,
                    segments = if (seededDraft) segCounter.count(draft) else st.segments,
                    draftSeeded = st.draftSeeded || conv != null,
                    // Feedback round 5 — no pin, no fallback copy.
                    pinnedOutsideWindow = if (conv?.pinnedMessageId == null) {
                        null
                    } else {
                        st.pinnedOutsideWindow
                    },
                )
            }
            // Feedback round 5 — resolve the pinned message when the pin
            // changes. A missing message (deleted by a path the explicit
            // delete hook did not cover — auto-purge, resync) self-heals:
            // the pin is cleared so no banner points at a ghost.
            resolvePinnedMessage(conv?.pinnedMessageId)
            // Round 67 — presence: the conversation just hydrated (or
            // re-emitted) — if the peer is already ENCRYPTED and the
            // thread is visible, the VIEWING can go out now.
            // Idempotent ([presenceActive] guard), so the per-message
            // re-emissions are no-ops.
            if (threadVisible) startPresence()
            // Client mode C2 — fetch-on-open: on the first conversation
            // emission, walk this thread's history from its stored
            // frontier (the engine no-ops when the thread is complete
            // or already fetched this session). Guarded to once per
            // ViewModel: the row re-emits on every message, and each
            // emission must not re-fetch. The engine is resolved via
            // the Hilt entry point — the constructor is at the
            // 20-parameter cap (same reason as
            // [recentReactionsStore] above).
            if (conv != null && !fetchOnOpenDone &&
                settings.state.value.mode == DeviceMode.CLIENT
            ) {
                fetchOnOpenDone = true
                viewModelScope.launch {
                    runCatching {
                        dagger.hilt.android.EntryPointAccessors.fromApplication(
                            context,
                            ClientSyncEngineEntryPoint::class.java,
                        ).clientSyncEngine().fetchThread(conversationId)
                    }.onFailure {
                        timber.log.Timber.w(it, "ThreadViewModel: fetch-on-open failed")
                    }
                }
            }
            // E2E — probe on thread open (design §2.4): opening a
            // thread is intent to talk, so the key exchange starts
            // here and the first message is usually encrypted
            // already. Once per ViewModel (the row re-emits on every
            // message). Hub mode only: a linked device holds no
            // identity keys and must never probe. A 1:1 thread
            // probes its peer; a group thread probes each member
            // who is not already ENCRYPTED (round 58 — group
            // encryption rides on the pairwise sessions, so a
            // member whose 1:1 handshake never started blocks the
            // group, and the open is the moment to start it). The
            // manager dispatches on the conversation and gates the
            // rest itself (probeable number, budget, state). The
            // three-way gate reads as one named condition (and
            // keeps the `if` under Detekt's complexity ceiling).
            val e2eShouldProbe = conv != null && !e2eProbeOnOpenDone &&
                settings.state.value.mode != DeviceMode.CLIENT
            if (e2eShouldProbe) {
                e2eProbeOnOpenDone = true
                runCatching { e2eEntryPoint().probeManager().onThreadOpened(conversationId) }
                    .onFailure {
                        timber.log.Timber.w(it, "ThreadViewModel: e2e probe-on-open failed")
                    }
            }
            // E2E — ACTIVATED-notice backfill on thread open (round
            // 48): a conversation that re-established encryption
            // under round 46 never got its second ACTIVATED pill
            // (round 47's recordActivated only runs on a new bundle
            // or encrypted message), so its latest pill still says
            // "Encryption ended" while encryption is working. The
            // backfill itself stays 1:1-only (it reads the single
            // peer row), on the same once-per-ViewModel, hub-only
            // gate as the probe above — a linked device holds no
            // peer rows of its own and receives its notices from
            // the hub. The backfill itself is self-limiting (after
            // the insert the latest notice is ACTIVATED), so the
            // guard only stops the redundant reads on later row
            // emissions.
            val e2eShouldBackfill = conv != null && !conv.isGroup &&
                !e2eBackfillOnOpenDone &&
                settings.state.value.mode != DeviceMode.CLIENT
            if (e2eShouldBackfill) {
                e2eBackfillOnOpenDone = true
                conv?.firstAddress?.normalized?.let { address ->
                    viewModelScope.launch {
                        runCatching {
                            val e2e = e2eEntryPoint()
                            val peer = e2e.peerRepository().getPeer(address)
                            e2e.noticeStore()
                                .backfillActivatedIfNeeded(conversationId, peer)
                        }.onFailure {
                            timber.log.Timber.w(it, "ThreadViewModel: e2e notice backfill failed")
                        }
                    }
                }
            }
        }.launchIn(viewModelScope)
        combine(
            convFlow.map { conv ->
                conv?.let {
                    Triple(
                        it.addresses.map { a -> a.raw },
                        it.isGroup,
                        // Round 44 — the cached display name rides
                        // along so the stale-name heal below can see
                        // it without a second read (and a cleared
                        // name re-emits, re-running the lookup once
                        // with the guard already closed).
                        it.displayName,
                    )
                }
            }.distinctUntilChanged(),
            contactPhotoTick,
            peerProfileStore?.flow ?: kotlinx.coroutines.flow.flowOf(emptyMap()),
            peerProfileStore?.avatarVersion ?: kotlinx.coroutines.flow.flowOf(0L),
            settings.state.map { it.conversations.useAddressBookPhotos }
                .distinctUntilChanged(),
        ) { address, _, profiles, _, useAddressBookPhotos ->
            Triple(address, profiles, useAddressBookPhotos)
        }
            .onEach { (address, peerProfiles, useAddressBookPhotos) ->
                val numbers = address?.first.orEmpty()
                val isGroup = address?.second == true
                val displayName = address?.third
                // v1.28.13 (MR F-Droid !38458) — sans `READ_CONTACTS`, la recherche lève
                // `SecurityException` ; non rattrapée dans `viewModelScope`, ouvrir n'importe quelle
                // conversation faisait planter l'app (jumeau de `ComposeViewModel.chargerContacts`).
                // « Contact introuvable » est le bon repli ICI : il ne fait que proposer « Ajouter
                // aux contacts », que l'appli Contacts du système traite sans notre permission.
                // Round 33 — every address is looked up, not just the
                // first: a group needs each member's photo for the
                // details panel (Members rows + header minis), the
                // same lookup the main list uses for its group
                // avatars. A 1:1 thread has one address, so its
                // behaviour is unchanged.
                val contacts = numbers.mapNotNull { numero ->
                    com.relay.sms.core.result
                        .runCatchingCancellable { contactRepo.lookupByPhone(numero) }
                        .getOrNull()?.let { numero to it }
                }.toMap()
                val firstContact = numbers.firstOrNull()?.let { contacts[it] }

                // Round 74 — the pushed peer profiles, for the
                // contact fallbacks below: a peer that is not a
                // contact shows their pushed name and avatar
                // thumbnail instead of the number / initials.
                // Read once per lookup pass (the store flow's
                // current map); a null store reads as empty.
                fun peerThumbnailUri(raw: String): String? {
                    val canonical = raw.canonicalPhone()
                    val record = peerProfiles[canonical] ?: return null
                    val hash = record.avatarHashHex ?: return null
                    return peerProfileStore?.displayAvatarFile(canonical, hash)?.let { file ->
                        android.net.Uri.fromFile(file).toString()
                    }
                }
                // Avatar fallback (2026-12-05), name half: a
                // contact entry with a BLANK name counts as no
                // contact name — it must not block the pushed
                // Relay name (the photo half already treats a
                // missing photo the same way).
                val peerDisplayName = if (
                    !isGroup &&
                    (firstContact?.displayName.isNullOrBlank() || !useAddressBookPhotos)
                ) {
                    numbers.firstOrNull()?.let { raw ->
                        peerProfiles[raw.canonicalPhone()]
                            ?.displayName?.takeIf { it.isNotBlank() }
                    }
                } else {
                    null
                }
                // The group title under the same toggle (see
                // [UiState.groupDisplayName]): only recomposed
                // when a member actually pushed a name — with
                // none, the stored contact-joined title stands
                // (and a denied contacts lookup can never
                // degrade it to numbers).
                val groupDisplayName = if (!isGroup) {
                    null
                } else {
                    val members = numbers.map { raw ->
                        PeerProfileResolver.GroupMemberNames(
                            rawAddress = raw,
                            contactName = contacts[raw]?.displayName,
                            pushedName = peerProfiles[raw.canonicalPhone()]
                                ?.displayName,
                        )
                    }
                    if (members.any { !it.pushedName.isNullOrBlank() }) {
                        PeerProfileResolver.resolveGroupTitle(
                            useAddressBookPhotos,
                            members,
                        )
                    } else {
                        null
                    }
                }
                _state.update {
                    it.copy(
                        hasContact = firstContact != null,
                        // Feedback round 7 — header avatar photo, same lookup
                        // as the main list. Groups keep the group glyph, so
                        // the photo is only resolved for 1:1 threads.
                        // Round 74 — the pushed thumbnail is the
                        // fallback after the contact photo.
                        contactPhotoUri = if (isGroup) {
                            null
                        } else if (useAddressBookPhotos) {
                            firstContact?.photoUri?.takeIf { it.isNotBlank() }
                                ?: numbers.firstOrNull()?.let { peerThumbnailUri(it) }
                        } else {
                            // Toggle OFF: Relay only, never the
                            // contact photo as fallback.
                            numbers.firstOrNull()?.let { peerThumbnailUri(it) }
                        },
                        // Round 43 — the best available photo for the
                        // Details panel's 96dp header avatar (same
                        // lookup, same 1:1-only rule): the full-size
                        // photo when the contact has one, the
                        // thumbnail otherwise.
                        // Round 74 — the pushed thumbnail is the
                        // fallback after the contact photo here too.
                        contactPhotoLargeUri = if (isGroup) {
                            null
                        } else if (useAddressBookPhotos) {
                            firstContact?.photoFullUri?.takeIf { it.isNotBlank() }
                                ?: firstContact?.photoUri?.takeIf { it.isNotBlank() }
                                ?: numbers.firstOrNull()?.let { peerThumbnailUri(it) }
                        } else {
                            numbers.firstOrNull()?.let { peerThumbnailUri(it) }
                        },
                        // Round 74 — the pushed display name for a
                        // 1:1 thread with no contact (see the field).
                        peerDisplayName = peerDisplayName,
                        groupDisplayName = groupDisplayName,
                        contactId = if (isGroup) null else firstContact?.id,
                        contactName = if (isGroup) {
                            null
                        } else {
                            firstContact?.displayName?.takeIf { it.isNotBlank() }
                        },
                        contactEmails = if (isGroup) {
                            emptyList()
                        } else {
                            firstContact?.emails.orEmpty()
                        },
                        memberNames = if (!isGroup) {
                            it.memberNames
                        } else {
                            it.memberNames + numbers.mapNotNull { numero ->
                                val contactName = contacts[numero]?.displayName
                                    ?.takeIf { name -> name.isNotBlank() }
                                val pushedName = peerProfiles[
                                    numero.canonicalPhone(),
                                ]?.displayName?.takeIf { name -> name.isNotBlank() }
                                val resolved = if (useAddressBookPhotos) {
                                    contactName ?: pushedName
                                } else {
                                    pushedName ?: contactName
                                }
                                resolved?.let { name -> numero to name }
                            }.toMap()
                        },
                        memberPhotos = if (!isGroup) {
                            emptyMap()
                        } else {
                            // Round 74 — a group member's photo is
                            // the contact photo, falling back to
                            // their pushed thumbnail (same rule as
                            // the 1:1 header above), in address order.
                            numbers.mapNotNull { numero ->
                                val contactPhoto = contacts[numero]?.photoUri
                                    ?.takeIf { it.isNotBlank() }
                                val uri = if (useAddressBookPhotos) {
                                    contactPhoto ?: peerThumbnailUri(numero)
                                } else {
                                    peerThumbnailUri(numero)
                                }
                                uri?.let { numero to it }
                            }.toMap()
                        },
                    )
                }
                // Round 44 — self-heal a stale cached display name.
                // Android's PhoneLookup used to match on the last 7
                // digits, so a conversation could be cached under
                // the wrong contact's name ("Maria" for a number
                // that is not hers) and the name was never
                // corrected. The live lookup above is now strict:
                // when it says "no contact" for a 1:1 thread that
                // still carries a cached name, the name is stale
                // and the repository clears it (permission-gated
                // there — a denied lookup never clears). Groups
                // are excluded: their display name is the joined
                // member names, never one lookup.
                if (!isGroup && firstContact == null && !displayName.isNullOrBlank()) {
                    val firstNumber = numbers.firstOrNull()
                    if (firstNumber != null) {
                        com.relay.sms.core.result.runCatchingCancellable {
                            repo.clearStaleDisplayName(conversationId, firstNumber)
                        }.onFailure {
                            timber.log.Timber.w(it, "ThreadViewModel: stale display-name clear failed")
                        }
                    }
                }
            }
            .launchIn(viewModelScope)

        // v1.24.0 (finding A) — fenêtre bornée au lieu du fil entier. Les statistiques
        // (`messageCount`, `firstMessageAt`, `lastMessageAt`) viennent d'un agrégat SQL sur TOUT
        // le fil, jamais de la fenêtre : le panneau d'infos décrit la conversation, pas la tranche
        // chargée en mémoire.
        // Feedback round 6 — the first window only SCHEDULES the mark-read
        // (see [scheduleDeferredMarkRead]): marking read here wrote to Room
        // mid-transition, re-emitting the window and recomposing the whole
        // visible list a second time inside the open animation.
        repo.observeMessagesWindow(conversationId, windowSpec).onEach { window ->
            val msgs = window.messages
            // Diagnostics only (null while off): window timing +
            // media counts, so an HD-heavy open can be told from
            // a slow query. Counts only, never content.
            openTrace?.let { trace ->
                val attachments = msgs.flatMap { it.attachments }
                trace.markWindow(
                    "msgs=${msgs.size} total=${window.totalCount} " +
                        "attach=${attachments.size} " +
                        "img=${attachments.count { it.isImage }} " +
                        "vid=${attachments.count { it.isVideo }} " +
                        "aud=${attachments.count { it.isAudio }} " +
                        "chunked=${attachments.count { chunkedTransferMessageId(it.fileName) != null }} " +
                        "enc=${msgs.count { it.encrypted }} " +
                        "attachKB=${attachments.sumOf { it.sizeBytes } / 1024} " +
                        "hasMore=${window.hasMore}",
                )
            }
            resoudreNomsDesExpediteurs(msgs)
            _state.update {
                it.copy(
                    isLoading = false,
                    messages = msgs,
                    // Instant bubbles retire the moment their
                    // real row lands in the window.
                    optimisticSends =
                    pruneLandedOptimisticSends(it.optimisticSends, msgs),
                    landedOptimisticKeys = (
                        it.landedOptimisticKeys +
                            landedOptimisticKeyPairs(it.optimisticSends, msgs)
                        ).entries.toList().takeLast(LANDED_OPTIMISTIC_KEY_LIMIT)
                        .associate { entry -> entry.key to entry.value },
                    hasMoreMessages = window.hasMore,
                    hasMoreNewerMessages = window.hasMoreNewer,
                    // Only the emission carrying the widened newer
                    // side (or exhausting it) closes the load — a
                    // live arrival below the anchor must not reopen
                    // the guard mid-page. See [loadingNewerAfterWindow].
                    isLoadingNewer = loadingNewerAfterWindow(
                        pendingCount = pendingNewerCount,
                        loadedNewerCount = msgs.indexOfFirst { msg ->
                            msg.id == windowAnchor.value?.messageId
                        }.takeIf { idx -> idx >= 0 }?.let { idx -> msgs.size - 1 - idx } ?: 0,
                        hasMoreNewer = window.hasMoreNewer,
                    ).also { stillLoading ->
                        if (!stillLoading) pendingNewerCount = null
                    },
                    // Only the emission carrying the widened window
                    // closes a user-started load: a message arriving
                    // between the scroll and that emission must not
                    // reopen the `loadOlder` guard (a second page
                    // would jump in one go). With no load in flight
                    // this is always false, so live chunk arrivals
                    // never raise the pill.
                    isLoadingOlder = loadingOlderAfterWindow(
                        pendingLimit = pendingOlderLimit,
                        windowSize = msgs.size,
                        hasMore = window.hasMore,
                    ).also { stillLoading ->
                        if (!stillLoading) pendingOlderLimit = null
                    },
                    messageCount = window.totalCount,
                    firstMessageAt = window.firstMessageAt,
                    lastMessageAt = window.lastMessageAt,
                )
            }
            // v1.11.0 audit P1 — recompute les verdicts smishing sur IO
            // dispatcher quand la liste de messages change (ajout, suppression,
            // edit). Le calcul reste limité aux INCOMING messages qui n'ont
            // pas encore de verdict cached → coût O(delta) en pratique.
            if (_state.value.smishingDetectionEnabled) {
                recomputeSmishingVerdicts(msgs)
            }
            scheduleDeferredMarkRead()
            // A readable message landing while viewing earns
            // its receipt promptly (the honest replacement
            // for presence-derived live Read): deduped by the
            // watermark, capped at readable incoming.
            if (threadVisible && readMarked) {
                maybeSendReadReceipt(incomingWhileViewing = true)
            }
        }.launchIn(viewModelScope)

        // Round 71 item 21 — scheduled messages inline in the
        // thread: the pending schedules for THIS conversation,
        // observed live so a schedule created here (or on a linked
        // device, via the `schedule_message` frame) appears below
        // the newest message, and a cancelled / fired one leaves
        // with it. The delayed-send banner's row is excluded by
        // the filter (the banner already shows it) — the combine
        // with the banner id re-runs the filter when a delayed
        // send starts or clears, so the row never flashes inline
        // in between. The repository is resolved via the entry
        // point (the constructor is at the Detekt 20-parameter
        // cap); a failed resolution (JVM unit tests with a mocked
        // context) leaves the list empty and the thread works
        // without the inline bubbles.
        viewModelScope.launch {
            val scheduledRepo = scheduledRepositoryOrNull() ?: return@launch
            combine(
                scheduledRepo.observePending(),
                state.map { it.delayedSend?.id }.distinctUntilChanged(),
            ) { rows, delayedId ->
                ScheduledInline.pendingScheduledForConversation(
                    rows = rows,
                    conversationId = conversationId,
                    isClientMode = cachedSettings.value.mode == DeviceMode.CLIENT,
                    delayedSendId = delayedId,
                )
            }.collect { pending ->
                _state.update { it.copy(pendingScheduled = pending) }
            }
        }

        // E2E — the peer state + notices for this conversation, observed
        // live (see [E2eThreadEntryPoint] for why the entry point, not
        // the constructor). A failed resolution (JVM tests with a mocked
        // context) leaves the thread plain: E2E is additive, never
        // load-bearing. Groups have no peer row — the address is null
        // there and the state stays UNKNOWN; groups observe their own
        // group state instead (round 49, design §13).
        runCatching { e2eEntryPoint() }.getOrNull()?.let { e2e ->
            convFlow.map { conv ->
                conv?.takeIf { !it.isGroup }?.firstAddress?.normalized
            }.distinctUntilChanged()
                .flatMapLatest { address ->
                    if (address == null) {
                        flowOf(null)
                    } else {
                        e2e.peerRepository().observePeer(address)
                    }
                }
                .onEach { peer ->
                    val incidentAt = peer?.address?.let { address ->
                        runCatching {
                            e2e.probeManager().rescueIncidentAt(address)
                        }.getOrNull()
                    }
                    val bannerDismissed = if (peer != null && incidentAt != null) {
                        runCatching {
                            e2e.probeManager()
                                .rescueBannerDismissed(peer.address, incidentAt)
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    _state.update {
                        it.copy(
                            e2ePeerState = peer?.state ?: E2ePeerState.UNKNOWN,
                            e2eVerified = peer?.verified == true,
                            e2eRescueIncidentAtMs = incidentAt,
                            e2eRescueBannerDismissed = bannerDismissed,
                        )
                    }
                    // Round 62 — the session established while the
                    // user was already typing: the draft is
                    // non-empty but no START ever went out (the
                    // send gate was closed), so start now.
                    if (peer?.state == E2ePeerState.ENCRYPTED &&
                        _state.value.draft.isNotBlank() && !typingActive
                    ) {
                        onTypingDraftChanged(draftEmpty = false)
                    }
                    // Round 67 — the session established while the
                    // thread was already open: no VIEWING ever went
                    // out (the send gate was closed), so start now
                    // — but only while the thread is visible. The
                    // header status is re-derived too: a presence
                    // signal recorded before the session existed
                    // becomes displayable now.
                    if (peer?.state == E2ePeerState.ENCRYPTED && threadVisible) {
                        startPresence()
                    }
                    refreshPeerPresence()
                }
                .launchIn(viewModelScope)
            // Round 62 — typing indicators (receive side): the
            // peer-typing set, mapped to this conversation. The
            // thread shows the animated bubble above the composer
            // while its id is in the set.
            e2e.typingManager().typingConversationIds
                .onEach { ids ->
                    _state.update { it.copy(isPeerTyping = conversationId in ids) }
                }
                .launchIn(viewModelScope)
            // Round 65 — typing indicators in groups: the live
            // senders for this conversation (canonical addresses,
            // groups only). The names are resolved next to the
            // member names ([refreshTypingSenderNames]), so the
            // thread can show WHO is typing.
            e2e.typingManager().typingSenders
                .onEach { senders ->
                    val addresses = (senders[conversationId] ?: emptySet()).sorted()
                    _state.update { it.copy(typingSenderAddresses = addresses) }
                    refreshTypingSenderNames()
                }
                .launchIn(viewModelScope)
            convFlow.map { conv ->
                conv?.takeIf { it.isGroup }?.addresses?.map { it.raw }
            }.distinctUntilChanged()
                .flatMapLatest { members ->
                    if (members.isNullOrEmpty()) {
                        flowOf(GroupEncryptionState.Plain(PlainReason.NOT_A_GROUP, emptyList()))
                    } else {
                        e2e.groupStateProvider().observeGroupState(members)
                    }
                }
                .onEach { groupState ->
                    _state.update { it.copy(e2eGroupState = groupState) }
                    // Round 72 — the group became encrypted while
                    // the thread was already open: no VIEWING ever
                    // went out (the send gate was closed), so start
                    // now — but only while the thread is visible.
                    // The mirror of the 1:1 peer-state observer
                    // above. The header status is re-derived too:
                    // a group presence signal recorded before the
                    // group was encrypted becomes displayable now.
                    if (groupState == GroupEncryptionState.Encrypted && threadVisible) {
                        startPresence()
                    }
                    refreshGroupPresence()
                }
                .launchIn(viewModelScope)
            // E2E groups — the per-member Details labels, derived
            // from the same peer rows as the group state above and
            // keyed by raw member address for the panel. The whole
            // peer table is the input (like the group-state
            // provider): Room re-emits on any peer write and the
            // derivation re-runs for these members only.
            convFlow.map { conv ->
                conv?.takeIf { it.isGroup }?.addresses?.map { it.raw }
            }.distinctUntilChanged()
                .flatMapLatest { members ->
                    if (members.isNullOrEmpty()) {
                        flowOf(emptyMap())
                    } else {
                        e2e.peerRepository().observeAllPeers().map { peers ->
                            val peerByAddress = peers.associateBy {
                                it.address.canonicalPhone()
                            }
                            members.associateWith { raw ->
                                val peer = peerByAddress[raw.canonicalPhone()]
                                E2eMemberLabel.derive(peer?.state, peer?.verified == true)
                            }
                        }
                    }
                }
                .onEach { labels ->
                    _state.update { it.copy(e2eMemberLabels = labels) }
                }
                .launchIn(viewModelScope)
            // Carrier-blocked pills expire with the cooldown:
            // prune the row (the deletion syncs to linked
            // devices) and never render an expired one.
            viewModelScope.launch {
                runCatching { e2e.noticeStore().pruneExpiredCarrierBlocked() }
            }
            e2e.noticeStore().observeNotices(conversationId)
                .onEach { notices ->
                    val nowMs = System.currentTimeMillis()
                    val visible = notices.filterNot { notice ->
                        com.relay.sms.e2e.E2eNoticeStore
                            .isCarrierBlockedExpired(notice, nowMs)
                    }
                    _state.update {
                        it.copy(
                            e2eNotices = visible.map { notice ->
                                E2eNoticeUi(
                                    id = notice.id,
                                    kind = notice.kind,
                                    date = notice.date,
                                    subject = notice.subject,
                                )
                            },
                        )
                    }
                    val nextExpiry = visible
                        .map {
                            com.relay.sms.e2e.E2eNoticeStore
                                .carrierBlockedUntil(it)
                        }
                        .filter { it > nowMs }
                        .minOrNull()
                    if (nextExpiry != null) {
                        viewModelScope.launch {
                            kotlinx.coroutines.delay(nextExpiry - nowMs + 50)
                            runCatching {
                                e2e.noticeStore().pruneExpiredCarrierBlocked()
                            }
                            val afterMs = System.currentTimeMillis()
                            _state.update { state ->
                                state.copy(
                                    e2eNotices = state.e2eNotices.filterNot {
                                        com.relay.sms.e2e.E2eNoticeStore
                                            .isCarrierBlockedExpired(
                                                it.kind,
                                                it.date,
                                                it.subject,
                                                afterMs,
                                            )
                                    },
                                )
                            }
                        }
                    }
                }
                .launchIn(viewModelScope)
        }

        // Round 67 — last active / presence (receive side): the
        // peer-activity store, mapped to this conversation. Either
        // flow re-derives the header status (see
        // [refreshPeerPresence]): the active set flips "Active
        // now" on and off, the timestamps feed "Last seen …".
        runCatching { presenceEntryPoint() }.getOrNull()?.let { presence ->
            presence.presenceManager().activeConversationIds
                .onEach { refreshPeerPresence() }
                .launchIn(viewModelScope)
            presence.presenceManager().lastSeenMs
                .onEach { refreshPeerPresence() }
                .launchIn(viewModelScope)
            // Round 72 — group presence (receive side): the
            // per-member store, mapped to this conversation.
            // Either flow re-derives the header list (see
            // [refreshGroupPresence]): the active senders flip
            // members in and out of "active", the timestamps
            // feed "Last seen …".
            presence.presenceManager().groupActiveSenders
                .onEach { refreshGroupPresence() }
                .launchIn(viewModelScope)
            presence.presenceManager().groupLastSeenMs
                .onEach { refreshGroupPresence() }
                .launchIn(viewModelScope)
            // Bottom state drives live Read (bottom only, not
            // merely active): re-derive on every flip.
            presence.presenceManager().bottomConversationIds
                .onEach { refreshPeerPresence() }
                .launchIn(viewModelScope)
            presence.presenceManager().groupBottomSenders
                .onEach { refreshGroupPresence() }
                .launchIn(viewModelScope)
        }

        // Best-effort: drop yesterday's orphan recordings from the cache on screen open.
        voiceRecorder.pruneOld()
    }

    /**
     * v1.28.3 (F22) — numéro de révision du brouillon, incrémenté à chaque frappe.
     *
     * Un envoi n'est pas instantané : `SendSmsUseCase` écrit côté système, miroite en Room puis
     * appelle `SmsManager`, et le champ de saisie reste actif pendant tout ce temps (seul le
     * bouton d'envoi est gardé par `isSending`). L'utilisateur peut donc commencer un NOUVEAU
     * message avant que le précédent ne se conclue — d'autant plus sur le chemin MMS, où le
     * commentaire M2 ci-dessous chiffre lui-même la fenêtre à 1-5 s.
     *
     * On efface donc le brouillon seulement si personne n'y a touché depuis le dispatch. Cf.
     * [effacerBrouillonSiIntact]. Une révision plutôt qu'une comparaison de texte : ce qu'on
     * veut savoir est « l'utilisateur a-t-il repris la main ? », pas « le texte se trouve-t-il
     * être le même ? ».
     */
    private var draftRevision = 0L

    /** Sticker tap awaiting the confirm-before-send dialog, if any. */
    private var pendingStickerConfirm: (() -> Unit)? = null

    /** Monotonic id source for [OptimisticSend] instant bubbles. */
    private var nextOptimisticSendId = 1L

    /**
     * Adds the instant bubble for a media / sticker send (see
     * [OptimisticSend]) and returns its id. Called in the send
     * tap, before any preparation, so the thread shows the
     * bubble immediately on phone and tablet alike.
     */
    private fun addOptimisticSend(
        previewFile: java.io.File? = null,
        previewUri: String? = null,
        mimeType: String,
        caption: String = "",
        attachmentCount: Int = 1,
        isSticker: Boolean = false,
        isChunkedSticker: Boolean = false,
        matchNames: Set<String> = emptySet(),
        matchByToken: Boolean = false,
    ): Long {
        val id = nextOptimisticSendId++
        // Capture the preview cache key NOW, in the tap, while
        // the staged file still exists: dispatch promotes
        // (renames) it away on IO, possibly before the tile's
        // first composition, and a key computed then reads
        // 0:0 and misses the staged chip's decode — the grey
        // Processing tile on 7485018d (Kristin 2026-12-23).
        val previewCacheKey = optimisticPreviewCacheKey(previewFile)
        ThreadOpenDiagnostics(context).append(
            "media-send add id=$id mime=$mimeType " +
                "cacheKey=$previewCacheKey " +
                "previewBytes=${previewFile?.length()}",
        )
        val send = OptimisticSend(
            id = id,
            previewFile = previewFile,
            previewCacheKey = previewCacheKey,
            previewUri = previewUri,
            mimeType = mimeType,
            caption = caption,
            attachmentCount = attachmentCount,
            isSticker = isSticker,
            isChunkedSticker = isChunkedSticker,
            matchNames = matchNames,
            matchByToken = matchByToken,
            baselineMaxMessageId =
            _state.value.messages.maxOfOrNull { it.id } ?: 0L,
        )
        _state.update { it.copy(optimisticSends = it.optimisticSends + send) }
        return id
    }

    /** Fills in a tile's row-matching names once they are known. */
    private fun updateOptimisticMatchNames(id: Long, matchNames: Set<String>) {
        _state.update { state ->
            state.copy(
                optimisticSends = state.optimisticSends.map { send ->
                    if (send.id == id) send.copy(matchNames = matchNames) else send
                },
            )
        }
    }

    private fun removeOptimisticSend(id: Long?) {
        if (id == null) return
        _state.update { state ->
            state.copy(
                optimisticSends = state.optimisticSends.filterNot { it.id == id },
            )
        }
    }

    /**
     * A send finished. Failure removes the instant bubble now
     * (the re-staged attachment / snackbar speaks, as before).
     * Success normally already pruned it when the real row
     * landed; the delayed removal is only a bound so a row
     * whose name never matches cannot leave a stuck tile.
     */
    private fun finishOptimisticSend(id: Long?, success: Boolean) {
        if (id == null) return
        val landedNow = _state.value.optimisticSends
            .firstOrNull { it.id == id }
            ?.let { optimisticSendLanded(it, _state.value.messages) }
        ThreadOpenDiagnostics(context).append(
            "media-send finish id=$id success=$success landed=$landedNow",
        )
        if (!success) {
            removeOptimisticSend(id)
            return
        }
        // Success means the real row is mirrored in the
        // database, but the window emission carrying it may
        // not have reached state yet. Removing the tile now
        // left a frame with NEITHER tile nor row — the list
        // collapsed by one tile height and flashed the
        // pre-send position (Kristin 2026-12-22). Retire
        // only once the row is in state (the prune in the
        // window collector does that atomically, with the
        // landed-key anchor); the delayed removal is only a
        // bound for a row whose match never lands, so no
        // stuck tile. A duplicate can show only in that
        // missed-match bound, never on the normal path.
        val send = _state.value.optimisticSends.firstOrNull { it.id == id }
            ?: return
        if (optimisticSendLanded(send, _state.value.messages)) {
            removeOptimisticSend(id)
            return
        }
        viewModelScope.launch {
            delay(OPTIMISTIC_SEND_LINGER_MS)
            removeOptimisticSend(id)
        }
    }

    /**
     * Large picks (>64 MB) waiting on the warning dialog, in
     * pick order. An entry is either a not-yet-copied pick
     * ([PendingLargeAttachment.uri] set — the declared size
     * warned before any copy) or an already-copied file whose
     * provider declared no size ([PendingLargeAttachment.file]
     * set — it warned after the bounded copy, before staging).
     */
    private val pendingLargeAttachments =
        ArrayDeque<PendingLargeAttachment>()

    private data class PendingLargeAttachment(
        val uri: android.net.Uri?,
        val kind: com.relay.sms.ui.components.AttachmentKind,
        val sizeBytes: Long,
        val file: java.io.File? = null,
        val mimeType: String? = null,
        val displayName: String? = null,
    )

    fun updateDraft(text: String) {
        // E2E edit/delete — while editing, keystrokes go to the
        // edit session, never to the draft: the saved draft (and
        // its persistence) stays untouched, and no typing signal
        // goes out for text that is not a new message.
        val editing = _state.value.editingMessage
        if (editing != null) {
            if (!editing.isSaving) {
                _state.update { it.copy(editingMessage = editing.copy(text = text)) }
            }
            return
        }
        updateDraftInternal(text, notifyTyping = true)
    }

    /**
     * E2E edit/delete — opens the composer edit session for an
     * eligible message (the menu only offers Edit then; the
     * check repeats here so a stale menu cannot open one). The
     * draft, staged attachments and reply state stay untouched
     * underneath and come back when the session ends.
     */
    fun startEditMessage(message: Message) {
        if (!message.isE2eEditEligible()) return
        _state.update {
            it.copy(
                editingMessage = EditingMessage(
                    messageId = message.id,
                    originalBody = message.body,
                    text = message.body,
                ),
            )
        }
    }

    /** E2E edit/delete — cancels the edit session, restoring the composer as it was. */
    fun cancelEditMessage() {
        if (_state.value.editingMessage?.isSaving == true) return
        _state.update { it.copy(editingMessage = null) }
    }

    /**
     * E2E edit/delete — saves the edit session. An unchanged
     * text just cancels (no dispatch, no revision bump). A
     * blank text or a failed dispatch keeps the session open
     * with the text intact and shows why; success closes the
     * session and the prior draft/attachments/reply reappear
     * exactly as they were. Hub mode applies through the
     * mutation manager and broadcasts to linked devices;
     * client mode awaits the hub's verdict over the link (its
     * broadcast applies the new body here).
     */
    fun saveEditMessage() {
        val editing = _state.value.editingMessage
            ?.takeUnless { vaultMessageBlocked() } ?: return
        if (editing.isSaving) return
        if (editing.text == editing.originalBody) {
            _state.update { it.copy(editingMessage = null) }
            return
        }
        if (editing.text.isBlank()) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.thread_edit_message_failed),
                    isError = true,
                ),
            )
            return
        }
        _state.update { it.copy(editingMessage = editing.copy(isSaving = true)) }
        viewModelScope.launch {
            val outcome = if (_state.value.isClientMode) {
                clientActionSenderOrNull()?.editMessage(editing.messageId, editing.text)
                    ?: Outcome.Failure(AppError.ClientOffline)
            } else {
                val entryPoint = mutationEntryPointOrNull()
                val result = entryPoint?.let {
                    runCatching {
                        it.mutationManager().editMessage(editing.messageId, editing.text)
                    }.getOrNull()
                } ?: Outcome.Failure(AppError.Validation("edit unavailable"))
                if (result is Outcome.Success && entryPoint != null) {
                    // Broadcast the applied row to linked devices
                    // (the states watch is the backstop for
                    // sessions whose watch covers the message).
                    val applied = repo.findMessageById(editing.messageId)
                    if (applied != null) {
                        entryPoint.mutationForwarder().onMessageEdited(
                            SyncProtocol.MessageUpdated(
                                messageId = applied.id.toString(),
                                conversationId = applied.conversationId.toString(),
                                body = applied.body,
                                editedAt = applied.editedAt,
                                editRevision = applied.editRevision,
                                e2eMessageId = applied.e2eMessageId,
                            ),
                        )
                    }
                }
                result
            }
            when (outcome) {
                is Outcome.Success -> _state.update { it.copy(editingMessage = null) }
                is Outcome.Failure -> {
                    _state.update { state ->
                        state.copy(
                            editingMessage = state.editingMessage?.copy(isSaving = false),
                        )
                    }
                    _events.tryEmit(
                        Event.ShowSnackbar(
                            context.getString(
                                com.relay.sms.R.string.thread_edit_message_failed,
                            ),
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /**
     * E2E edit/delete — the mutation manager + sync forwarder,
     * via the entry point (the constructor is at the Detekt
     * 20-parameter cap). Null when Hilt cannot serve it (JVM
     * unit tests with a mocked context).
     */
    private fun mutationEntryPointOrNull(): MessageMutationEntryPoint? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                MessageMutationEntryPoint::class.java,
            )
        }.getOrNull()

    /**
     * The shared draft write: bumps [draftRevision], updates the
     * state, persists the draft. [notifyTyping] is true only for
     * real keystrokes (the public [updateDraft], wired to the
     * composer's `onValueChange`): programmatic sets — the
     * delayed-send cancel restoring its text, the incoming-share
     * merge — must NOT start the typing signal, or the peer would
     * see "typing" when the user has not touched the keyboard.
     * The next real keystroke starts it.
     */
    private fun updateDraftInternal(text: String, notifyTyping: Boolean) {
        draftRevision++
        _state.update { it.copy(draft = text, segments = segCounter.count(text), draftSeeded = true) }
        viewModelScope.launch { repo.setDraft(conversationId, text.ifBlank { null }) }
        // Round 62 — typing indicators: every keystroke (and every
        // clear) runs the send decision.
        if (notifyTyping) onTypingDraftChanged(text.isBlank())
    }

    /**
     * Round 62 — typing indicators (send side): the draft-change
     * decision ([TypingIndicatorPolicy.typingAction]) plus the
     * heartbeat. START goes out once per episode: immediately on
     * a direct channel, or on SMS only once typing has been
     * sustained for the start delay
     * ([TypingIndicatorPolicy.SMS_START_DELAY_MS]) so a quick
     * reply sent inside that window costs no typing SMS; the
     * heartbeat job then re-sends it on the transport's cadence
     * ([TypingIndicatorPolicy.timingFor]) while the user keeps
     * typing; STOP goes out once, when the draft empties. The
     * send gate ([canSendTyping]) is read when START actually
     * goes out ([startTypingNow]), not at the first keystroke,
     * so a session establishing inside the delay still signals
     * and a cancelled pending start logs no refusal. Round 65 —
     * groups send too (the group frame, one data SMS per
     * member); the 1:1 send is synchronous, the group send is
     * async ([sendTypingNow]). Round 71 — every real keystroke
     * also refreshes the idle clock ([typingLastKeystrokeAtMs]):
     * the heartbeat stops the signal 5 s after the last one
     * instead of heartbeating a stale draft.
     */
    private fun onTypingDraftChanged(draftEmpty: Boolean) {
        typingLastKeystrokeAtMs = System.currentTimeMillis()
        when (TypingIndicatorPolicy.typingAction(typingActive, draftEmpty)) {
            TypingIndicatorPolicy.TypingAction.START -> scheduleOrStartTyping()
            TypingIndicatorPolicy.TypingAction.STOP -> stopTyping()
            // NONE with an emptied draft is a pending START whose
            // episode ended before any packet went out: cancel it
            // and send nothing (no STOP — nothing to stop).
            TypingIndicatorPolicy.TypingAction.NONE -> if (draftEmpty) cancelPendingTypingStart()
        }
    }

    /**
     * The transport this thread's typing packets ride to the
     * peer, for [TypingIndicatorPolicy.timingFor]: DIRECT while
     * a live direct channel (WebRTC) carries this 1:1 thread's
     * extras — typing then starts immediately (no 1.8 s SMS
     * start delay) and refreshes on the direct heartbeat, with
     * no SMS cadence limit on the direct path — and SMS
     * otherwise, where falling back re-applies the delay and
     * the slower heartbeat with no other change. Groups are
     * always SMS (no group direct channel).
     *
     * Client mode (tablet): the hub phone owns the channel, so
     * this device's own manager never reads connected — the
     * hub-synced state the composer placeholder already trusts
     * ([UiState.directExtrasConnected], fed by `direct_state`
     * frames) decides instead. Before 2026-12-30 the local
     * check alone ran here, so tablet typing always took the
     * SMS delay and heartbeat even while the hub forwarded it
     * over the direct channel for free.
     */
    private fun typingTransport(): TypingIndicatorPolicy.TypingTransport {
        val address = _state.value.conversation
            ?.takeIf { !it.isGroup && it.addresses.size == 1 }
            ?.addresses?.firstOrNull()?.raw
        val direct = address != null && if (_state.value.isClientMode) {
            _state.value.directExtrasConnected
        } else {
            directExtrasManagerOrNull()?.isConnected(address) == true
        }
        return if (direct) {
            TypingIndicatorPolicy.TypingTransport.DIRECT
        } else {
            TypingIndicatorPolicy.TypingTransport.SMS
        }
    }

    /**
     * Manual direct retry from Details: one tap bypasses the
     * automatic failure cooldown so Kristin can try
     * Wi-Fi/mobile-data/VPN combinations deliberately. The
     * manager keeps every other guard and starts at most one
     * offer; status output in Details shows the result. In
     * client mode the tap rides the `direct_retry` frame to
     * the hub phone, which runs the same manual path; the
     * resulting state comes back as `direct_state` frames.
     */
    fun retryDirectConnection() {
        val conversation = _state.value.conversation ?: return
        val addresses = conversation.addresses.map { it.raw }
        if (addresses.isEmpty()) return
        if (_state.value.isClientMode) {
            val sender = clientDirectRetrySenderOrNull() ?: return
            viewModelScope.launch {
                addresses.forEach { address ->
                    runCatching { sender.sendDirectRetry(conversationId, address) }
                }
            }
        } else {
            // Group Retry pokes every member through the
            // same bounded manual path (30s floor each).
            addresses.forEach { address ->
                directExtrasManagerOrNull()?.retryDirect(address)
            }
        }
    }

    /** Hub direct-state store via entry point, or null in JVM tests. */
    private fun clientDirectStateStoreOrNull(): com.relay.sms.sync.client.ClientDirectStateStore? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ClientDirectStateEntryPoint::class.java,
            ).clientDirectStateStore()
        }.getOrNull()

    /** Hub direct-retry sender via entry point, or null in JVM tests. */
    private fun clientDirectRetrySenderOrNull(): com.relay.sms.sync.client.ClientDirectRetrySender? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ClientDirectStateEntryPoint::class.java,
            ).clientDirectRetrySender()
        }.getOrNull()

    /** Direct-extras manager via entry point, or null in JVM tests. */
    private fun directExtrasManagerOrNull(): com.relay.sms.direct.DirectExtrasManager? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.direct.DirectExtrasEntryPoint::class.java,
            ).directExtrasManager()
        }.getOrNull()

    /**
     * Begins a typing episode: START now when the transport has
     * no start delay, otherwise arm the pending-start clock.
     * Keystrokes landing while it counts down re-read as START
     * ([typingActive] is still false) but must not reset it —
     * the delay measures sustained typing since the FIRST
     * keystroke, it is not a debounce. When the clock runs out
     * the episode must still be live (thread visible, draft
     * non-empty, no START out yet); emptying, sending or leaving
     * cancels the job first ([cancelPendingTypingStart]), so a
     * quick reply never reaches [startTypingNow] at all.
     */
    private fun scheduleOrStartTyping() {
        if (typingStartPendingJob != null) return
        val timing = TypingIndicatorPolicy.timingFor(typingTransport())
        if (timing.startDelayMs <= 0L) {
            startTypingNow()
            return
        }
        typingStartPendingJob = viewModelScope.launch {
            delay(timing.startDelayMs)
            typingStartPendingJob = null
            if (threadVisible && !typingActive && _state.value.draft.isNotBlank()) {
                startTypingNow()
            }
        }
    }

    /** Cancels a pending delayed START; no packet was sent, none is owed. */
    private fun cancelPendingTypingStart() {
        typingStartPendingJob?.cancel()
        typingStartPendingJob = null
    }

    /**
     * Sends the episode's START packet now: the send gate
     * ([canSendTyping]) closes the whole thing when the toggle
     * is off, or the thread has no live session — a refused or
     * failed send leaves [typingActive] false, arms the bounded
     * retry ([scheduleTypingRetry]), and the next keystroke
     * re-enters through the start delay as a fresh episode.
     */
    private fun startTypingNow() {
        if (!canSendTyping()) {
            logSignalReason(
                signal = "typing",
                reason = typingGateReason(),
            )
            scheduleTypingRetry()
            return
        }
        // Carrier-safe already off is the user's explicit
        // override: resume signals even if the timed
        // automatic pause is still running (HD/probes stay
        // paused). A fresh notice re-enables Carrier-safe
        // and clears this override.
        runCatching { carrierBlockStore.allowSignalsAfterExplicitOverride() }
        if (sendTypingNow(typing = true)) {
            typingRetryJob?.cancel()
            typingRetryJob = null
            typingActive = true
            typingLastSentAtMs = System.currentTimeMillis()
            logSignalReason("typing", SignalGatePolicy.Reason.SENT)
            armTypingHeartbeat()
        } else {
            logSignalReason(
                "typing",
                SignalGatePolicy.outcomeReason(typingGateReason(), sent = false),
            )
            scheduleTypingRetry()
        }
    }

    /**
     * Signal gate diagnostics (2026-12-14): records one
     * presence/typing verdict in the thread diagnostics ring
     * when it CHANGES (toggle-only, counts/reasons only — no
     * address, no text). This is what separates "Carrier-safe
     * silently re-enabled by a fresh notice" from "the timed
     * pause is still running" from "the packet was accepted
     * but never arrived" on the next device test.
     */
    private fun logSignalReason(signal: String, reason: SignalGatePolicy.Reason?) {
        val verdict = reason ?: SignalGatePolicy.Reason.SENT
        val previous = if (signal == "typing") {
            lastTypingSignalReason
        } else {
            lastPresenceSignalReason
        }
        if (verdict == previous) return
        if (signal == "typing") {
            lastTypingSignalReason = verdict
        } else {
            lastPresenceSignalReason = verdict
        }
        val cooldownUntil = runCatching {
            carrierBlockStore.signalBlockedUntil()
        }.getOrDefault(0L)
        signalDiagnostics?.append(
            "signal conv=$conversationId $signal=${verdict.name} " +
                "carrierSafe=${cachedSettings.value.sending.carrierSafeMode} " +
                "cooldownUntil=$cooldownUntil " +
                "peerState=${_state.value.e2ePeerState} " +
                "groupState=${_state.value.e2eGroupState}",
        )
    }

    /** The typing gate verdict, or null when a START may go out. */
    private fun typingGateReason(): SignalGatePolicy.Reason? {
        val conv = _state.value.conversation
        return SignalGatePolicy.gateReason(
            hasConversation = conv != null,
            // Typing has no blocked/Vault gate (presence does).
            threadClosed = false,
            toggleOn = cachedSettings.value.encryption.typingIndicators,
            carrierSafeMode = cachedSettings.value.sending.carrierSafeMode,
            encrypted = if (conv?.isGroup == true) {
                _state.value.e2eGroupState == GroupEncryptionState.Encrypted
            } else {
                _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
            },
            cooldownUntilMs = runCatching {
                carrierBlockStore.signalBlockedUntil()
            }.getOrDefault(0L),
            nowMs = System.currentTimeMillis(),
        )
    }

    /** The presence gate verdict, or null when a VIEWING may go out. */
    private fun presenceGateReason(): SignalGatePolicy.Reason? {
        val conv = _state.value.conversation
        return SignalGatePolicy.gateReason(
            hasConversation = conv != null,
            threadClosed = conv != null && (conv.blocked || conv.inVault ||
                conv.groupLeftAt != null || conv.groupBlockedAt != null),
            toggleOn = cachedSettings.value.encryption.presenceIndicators,
            carrierSafeMode = cachedSettings.value.sending.carrierSafeMode,
            encrypted = if (conv?.isGroup == true) {
                _state.value.e2eGroupState == GroupEncryptionState.Encrypted
            } else {
                _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
            },
            cooldownUntilMs = runCatching {
                carrierBlockStore.signalBlockedUntil()
            }.getOrDefault(0L),
            nowMs = System.currentTimeMillis(),
        )
    }

    /**
     * Typing retry (2026-12-14): one bounded retry of a
     * refused typing START while the draft sits non-empty in
     * the visible thread — at the carrier cooldown's end, or
     * after [PRESENCE_RETRY_MS] for a transient failure. The
     * mirror of [schedulePresenceRetry]; gates with their own
     * restart triggers (toggle, Carrier-safe, session) arm
     * nothing. Leaving / emptying the draft cancels it
     * ([stopTyping] / [onVisibilityChanged]).
     */
    private fun scheduleTypingRetry() {
        if (!threadVisible || typingActive) return
        val now = System.currentTimeMillis()
        val cooldownUntil = runCatching { carrierBlockStore.signalBlockedUntil(now) }
            .getOrDefault(0L)
        val delayMs = PresencePolicy.retryDelayMs(
            nowMs = now,
            cooldownUntilMs = cooldownUntil,
            canSend = canSendTyping(),
            retryMs = PRESENCE_RETRY_MS,
            slackMs = PRESENCE_RETRY_SLACK_MS,
        ) ?: return
        typingRetryJob?.cancel()
        typingRetryJob = viewModelScope.launch {
            delay(delayMs)
            if (threadVisible && !typingActive && _state.value.draft.isNotBlank()) {
                // Straight to START, not back through the start
                // delay: this draft already sustained past it
                // once and then sat out the whole retry wait.
                startTypingNow()
            }
        }
    }

    /**
     * Round 62 — whether a typing packet may go out right now:
     * the toggle is on and the thread has a live E2E session
     * (Relay-to-Relay, proven — a peer without a session has
     * not shown it runs Relay yet). Round 65 — groups: a group
     * thread needs the GROUP encrypted ([GroupEncryptionState
     * .Encrypted], every member ENCRYPTED + group-capable) —
     * the same "proven Relay" bar, per member.
     */
    private fun canSendTyping(): Boolean {
        val conv = _state.value.conversation ?: return false
        if (!cachedSettings.value.encryption.typingIndicators || cachedSettings.value.sending.carrierSafeMode) return false
        return if (conv.isGroup) {
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        } else {
            _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
        }
    }

    /**
     * Round 62 — one typing packet to this thread's peer (1:1),
     * synchronously. Round 65 — the unified send: a group thread
     * sends the group frame instead, one data SMS per member,
     * via [TypingIndicatorSender.sendGroupTyping] — that call
     * suspends (the group id needs a member-list lookup), so it
     * runs in [viewModelScope] and this returns `true`
     * optimistically (the heartbeat re-sends on the transport's
     * cadence, so a failed group send is retried, not lost). A
     * STOP launched from [onCleared] may be cancelled before it
     * runs — the receiver's expiry is the safety net there.
     * Round 71 — a tablet thread sends the `send_typing` frame
     * to the hub instead ([sendClientTypingNow]); the timing
     * around it (delayed START on SMS, heartbeat, STOP on clear
     * / leave, no STOP on send) is shared with this path.
     */
    private fun sendTypingNow(typing: Boolean): Boolean {
        val conv = _state.value.conversation ?: return false
        return if (_state.value.isClientMode) {
            sendClientTypingNow(typing)
        } else {
            sendHubTypingNow(conv, typing)
        }
    }

    /**
     * Round 62/65 — the hub half of [sendTypingNow], split out so
     * the client branch fits Detekt's ReturnCount cap: a group
     * thread sends the group frame, one data SMS per member, via
     * [TypingIndicatorSender.sendGroupTyping] — that call suspends
     * (the group id needs a member-list lookup), so it runs in
     * [viewModelScope] and this returns `true` optimistically (the
     * heartbeat re-sends on the transport's cadence, so a failed
     * group send is retried, not lost). A STOP launched from
     * [onCleared] may be cancelled before it runs — the
     * receiver's expiry is the safety net there.
     */
    private fun sendHubTypingNow(conv: Conversation, typing: Boolean): Boolean {
        val sender = runCatching { e2eEntryPoint() }.getOrNull()?.typingSender() ?: return false
        return if (conv.isGroup) {
            val members = conv.addresses.map { it.raw }
            if (members.isEmpty()) return false
            viewModelScope.launch {
                runCatching {
                    sender.sendGroupTyping(
                        members,
                        cachedSettings.value.sending.defaultSubId,
                        typing,
                    )
                }
            }
            true
        } else {
            sendTypingPacket(typing, sender)
        }
    }

    /**
     * Round 71 — tablet typing send: one `send_typing` frame to
     * the hub for this thread (START when [typing] is true, STOP
     * when false), via [ClientTypingSender]. The channel send
     * suspends, so it runs in [viewModelScope] and this returns
     * `true` optimistically, like the group path: the heartbeat
     * re-sends on the transport's cadence ([typingTransport] —
     * direct while the hub's channel is up, SMS otherwise), so
     * a failed frame is retried, not lost.
     * NonCancellable so a STOP launched from [onCleared] still
     * lands after the scope starts closing — the receiver's
     * expiry is the fallback if the link is already down, not the
     * plan. A sender Hilt cannot serve (JVM unit tests) reads as
     * a failed send, so no START ever goes out there.
     */
    private fun sendClientTypingNow(typing: Boolean): Boolean {
        val sender = clientTypingSenderOrNull() ?: return false
        viewModelScope.launch(NonCancellable) {
            runCatching { sender.sendTyping(conversationId, typing) }
        }
        return true
    }

    /** Round 62 — one typing packet to this thread's peer, synchronously. */
    private fun sendTypingPacket(typing: Boolean, sender: TypingIndicatorSender): Boolean {
        val conv = _state.value.conversation ?: return false
        val address = conv.takeIf { !it.isGroup }?.firstAddress?.normalized ?: return false
        return runCatching {
            sender.sendTyping(address, cachedSettings.value.sending.defaultSubId, typing)
        }.getOrDefault(false)
    }

    /**
     * Round 62 — stops the typing signal: cancels the heartbeat
     * and sends STOP once, if a START is out. Called when the
     * draft empties, when a message goes out, and when the
     * thread is left. Round 65 — a group STOP is async
     * ([sendTypingNow] launches it), so one launched from
     * [onCleared] may be cancelled before it runs; the
     * receiver's 20 s SMS expiry is the safety net there. Round 71 —
     * a tablet STOP is async the same way, but NonCancellable
     * ([sendClientTypingNow]), so it lands from [onCleared] too.
     */
    /**
     * A message went out: end the typing episode WITHOUT a
     * STOP packet (Kristin 2026-12-22, saves 1 segment per
     * message — the arriving message clears the receiver's
     * typing, expiry is the safety net). Heartbeat cancelled,
     * flag reset, so the next keystroke starts fresh. STOP
     * still goes out for draft-emptied / leave / idle /
     * scheduled (no message arriving yet) via [stopTyping].
     */
    private fun clearTypingAfterSend() {
        // A quick reply sent inside the SMS start delay cancels
        // the pending START here: no typing packet, no STOP.
        cancelPendingTypingStart()
        typingRetryJob?.cancel()
        typingRetryJob = null
        typingActive = false
        typingHeartbeatJob?.cancel()
        typingHeartbeatJob = null
    }

    private fun stopTyping() {
        // A pending delayed START and a pending refused-START
        // retry both die with the episode, even when no START
        // ever went out (leaving inside the delay is free).
        cancelPendingTypingStart()
        typingRetryJob?.cancel()
        typingRetryJob = null
        if (!typingActive) return
        typingActive = false
        typingHeartbeatJob?.cancel()
        typingHeartbeatJob = null
        sendTypingNow(typing = false)
    }

    /**
     * Round 62 — the heartbeat: a 1 s ticker that consults the
     * policy ([TypingIndicatorPolicy.heartbeatDue]) and re-sends
     * START when due. It also watches the gates — an emptied
     * draft or a lost session stops the signal instead of
     * heartbeating into the void. The cadence is the
     * transport's ([typingHeartbeatDue]): 10 s on SMS, 5 s on
     * a direct channel (client mode included while the hub's
     * channel is up — see [typingTransport]). The loop has no
     * refresh count cap: it re-sends for as long as typing
     * continues. Every mode stops the signal 5 s
     * after the last keystroke
     * ([isTypingIdleTimedOut], 2026-12-15 SMS-cap audit): hub
     * mode used to heartbeat a stale non-empty draft every 5 s
     * forever — 720 data SMS an hour — including after leaving
     * the thread, since nothing here checked visibility.
     */
    private fun armTypingHeartbeat() {
        typingHeartbeatJob?.cancel()
        typingHeartbeatJob = viewModelScope.launch {
            // No `break`: one exit flag keeps the loop to a single
            // jump (Detekt LoopWithTooManyJumpStatements). The job is
            // cancelled outright by [stopTyping], so the flag only
            // covers the gates going away mid-typing.
            var keepGoing = true
            while (typingActive && keepGoing) {
                delay(1_000L)
                // The draft emptied, the session/toggle went away,
                // or the user stopped typing 5 s ago:
                // stop the signal instead of heartbeating into the
                // void. (Named boolean, not an inline 4-way
                // condition — Detekt's ComplexCondition threshold
                // is 4.)
                val stopNow = !typingActive || !threadVisible ||
                    _state.value.draft.isBlank() ||
                    !canSendTyping() || isTypingIdleTimedOut()
                if (stopNow) {
                    stopTyping()
                    keepGoing = false
                } else {
                    val now = System.currentTimeMillis()
                    if (typingHeartbeatDue(now)) {
                        if (sendTypingNow(typing = true)) typingLastSentAtMs = now
                    }
                }
            }
        }
    }

    /**
     * Whether a heartbeat is due on the current transport's
     * cadence ([TypingIndicatorPolicy.timingFor]): every 10 s
     * on SMS, safely inside the peer's 20 s expiry even with
     * one heartbeat lost; every 5 s on a direct channel, inside
     * its 10 s expiry.
     */
    private fun typingHeartbeatDue(nowMs: Long): Boolean =
        TypingIndicatorPolicy.heartbeatDue(
            typingLastSentAtMs,
            nowMs,
            TypingIndicatorPolicy.timingFor(typingTransport()).heartbeatMs,
        )

    /**
     * Whether the user has gone idle: no real keystroke for 5 s
     * (the desktop/tablet rule, hub included since 2026-12-15).
     * The next keystroke re-sends START, so a thinking pause
     * costs one STOP + one START instead of a 5 s heartbeat
     * stream for as long as the draft sits untouched.
     */
    private fun isTypingIdleTimedOut(): Boolean =
        System.currentTimeMillis() - typingLastKeystrokeAtMs >= TYPING_IDLE_STOP_MS

    /**
     * Round 67 — last active / presence: the thread's presence
     * status as the header shows it, re-derived from the store's
     * current values. Shown only on a 1:1 ENCRYPTED conversation
     * (a group has no single peer; a non-encrypted peer has not
     * proven it runs Relay — a spoofed packet must not conjure a
     * status there): active while the peer's id is in the active
     * set, "Last seen" from the timestamp once it drops out,
     * nothing when no signal was ever recorded. Called from the
     * presence-flow collectors and from the peer-state observer
     * (the session flip is what makes a recorded signal
     * displayable). A failed entry-point resolution (JVM tests)
     * leaves the header on the number: presence is additive.
     */
    private fun refreshPeerPresence() {
        if (_state.value.conversation?.isGroup == true) {
            refreshGroupPresence()
            return
        }
        val manager = presenceManagerOrNull() ?: return
        val presence = peerPresenceFrom(manager)
        val encrypted = _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
        _state.update {
            it.copy(
                peerPresence = presence,
                // Live Read only while the peer is AT THE
                // BOTTOM (not merely active/scrolled), with
                // the read-receipts toggle on.
                peerViewingLiveRead = ReadReceiptPolicy.liveReadEnabled(
                    peerAtBottom = encrypted && manager.isBottom(conversationId),
                    readReceiptsEnabled = cachedSettings.value.encryption.readReceipts,
                ),
            )
        }
    }

    /** Round 67 — the header status for the current state + store values. */
    private fun peerPresenceFrom(manager: PresenceManager): PeerPresence {
        val conv = _state.value.conversation
        if (conv == null || conv.isGroup || _state.value.e2ePeerState != E2ePeerState.ENCRYPTED) {
            return PeerPresence.None
        }
        if (manager.isActive(conversationId)) return PeerPresence.Active
        val lastSeen = manager.lastSeenMsFor(conversationId) ?: return PeerPresence.None
        return PeerPresence.LastSeen(lastSeen)
    }

    /**
     * Round 72 — group presence: the thread's per-member
     * presence list as the header shows it, re-derived from
     * the store's current values. Shown only on an ENCRYPTED
     * group conversation (a 1:1 thread uses [peerPresence]
     * instead; a non-encrypted group has not proven its
     * members run Relay — a spoofed packet must not conjure a
     * status there): active members first, most recently seen
     * first within each half. Names come from [UiState
     * .memberNames] (keyed by raw address, matched on the
     * canonical form, like [refreshTypingSenderNames]) with the
     * raw address as the fallback — a member whose name arrives
     * later (their first bubble, or a typing lookup) re-runs
     * this through the member-names merge points. A failed
     * entry-point resolution (JVM tests) leaves the header on
     * the members line: presence is additive.
     */
    private fun refreshGroupPresence() {
        val manager = presenceManagerOrNull()
        val conv = _state.value.conversation
        // A 1:1 thread's live-Read flag is owned by
        // [refreshPeerPresence]; the group collectors firing
        // here must not clear it.
        if (conv != null && !conv.isGroup) return
        val groupEncrypted = conv?.isGroup == true &&
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        if (manager == null || !groupEncrypted) {
            if (_state.value.groupPresence.isNotEmpty() ||
                _state.value.peerViewingLiveRead
            ) {
                _state.update {
                    it.copy(groupPresence = emptyList(), peerViewingLiveRead = false)
                }
            }
            return
        }
        val active = manager.groupActiveSendersFor(conversationId)
        val bottom = manager.groupBottomSendersFor(conversationId)
        val names = _state.value.memberNames
        val byCanonical = names.entries
            .groupBy({ it.key.canonicalPhone() }, { it.value })
            .mapValues { it.value.first() }
        val entries = manager.groupLastSeenMs.value
            .filter { (key, _) -> key.first == conversationId }
            .map { (key, seenAtMs) ->
                val address = key.second
                GroupMemberPresence(
                    address = address,
                    name = byCanonical[address] ?: address,
                    active = address in active,
                    lastSeenMs = seenAtMs,
                    bottom = address in bottom,
                )
            }
            .sortedWith(
                compareByDescending<GroupMemberPresence> { it.active }
                    .thenByDescending { it.lastSeenMs },
            )
        // Group live Read: any member at the bottom.
        val liveRead = ReadReceiptPolicy.liveReadEnabled(
            peerAtBottom = bottom.isNotEmpty(),
            readReceiptsEnabled = cachedSettings.value.encryption.readReceipts,
        )
        if (entries != _state.value.groupPresence ||
            liveRead != _state.value.peerViewingLiveRead
        ) {
            _state.update {
                it.copy(groupPresence = entries, peerViewingLiveRead = liveRead)
            }
        }
    }

    /**
     * Round 67 — last active / presence (send side): VIEWING goes
     * out once, when the thread becomes visible with a live
     * session; the heartbeat job re-sends it every 20 s while the
     * thread stays open; STOP goes out once, when the thread is
     * left. The send gate ([canSendPresence]) closes the whole
     * thing when the toggle is off, the thread is a group, or
     * there is no live session — a failed send leaves
     * [presenceActive] false, so the next visibility episode
     * retries. Idempotent: a VIEWING already out is a no-op, so
     * the conversation, peer-state and visibility triggers below
     * can all call it freely.
     *
     * Round 72 — groups send too (the group frame, one data SMS
     * per member — see [canSendPresence] / [sendPresenceNow]);
     * the group send is async, so a STOP launched from
     * [onCleared] may be cancelled before it runs — the
     * receiver's 45 s active window is the safety net there,
     * the same as the group typing STOP.
     */
    private fun startPresence() {
        if (!threadVisible) return
        // A return inside the flap grace keeps the episode:
        // cancel the pending STOP, send nothing new. The
        // heartbeat never stopped, so the peer's signal is
        // unbroken and the episode clock keeps running.
        if (presenceActive) return
        if (!canSendPresence()) {
            logSignalReason("presence", presenceGateReason())
            // The carrier cooldown is the one gate with no
            // observer to retry us when it lifts (settings,
            // session and conversation flips all re-call
            // [startPresence] themselves) — arm the retry.
            schedulePresenceRetry()
            return
        }
        runCatching { carrierBlockStore.allowSignalsAfterExplicitOverride() }
        // Enter is not debounced: the packet carries where
        // the reader actually is (bottom within the leeway,
        // else scrolled) with its honest read claim.
        committedBottom = rawWithinBottomLeeway
        bottomTransitionJob?.cancel()
        bottomTransitionJob = null
        if (sendPresenceNow(presenceSignal(committedPresenceState()))) {
            presenceRetryJob?.cancel()
            presenceRetryJob = null
            presenceActive = true
            presenceLastSentAtMs = System.currentTimeMillis()
            presenceEpisodeStartedAtMs = presenceLastSentAtMs
            // SENT here means the sender accepted/coalesced the
            // packet — if the peer still sees a stale last-seen,
            // the packet died after acceptance (carrier/radio),
            // which the error log's sent-intent verdict separates.
            logSignalReason("presence", SignalGatePolicy.Reason.SENT)
        } else {
            logSignalReason(
                "presence",
                SignalGatePolicy.outcomeReason(presenceGateReason(), sent = false),
            )
            // Refused send (carrier cooldown in the sender, or
            // a transient radio failure): retry while visible
            // instead of staying silent for the whole episode.
            schedulePresenceRetry()
        }
    }

    /**
     * No-heartbeat presence (2026-12-16): VIEWING goes out once
     * on enter and STOP once on leave — no periodic beats. Real
     * activity (sending a message) refreshes the peer's bounded
     * active window, coalesced sender-side to one VIEWING per
     * [PresencePolicy.VIEWING_COALESCE_MS], so an active
     * conversation stays "Active now" for a few segments an
     * hour and a silent stare expires honestly.
     */
    private fun refreshPresenceOnActivity() {
        if (!presenceActive || !threadVisible || !canSendPresence()) return
        val now = System.currentTimeMillis()
        if (now - presenceLastSentAtMs < PresencePolicy.VIEWING_COALESCE_MS) return
        if (sendPresenceNow(presenceSignal(committedPresenceState()))) {
            presenceLastSentAtMs = now
        }
    }

    /** The committed viewing state (bottom/scrolled). */
    private fun committedPresenceState(): PresenceState =
        if (committedBottom) PresenceState.ViewingBottom else PresenceState.ViewingScrolled

    /**
     * The honest read claim right now: at the bottom (within
     * the leeway) it is the newest readable incoming message;
     * scrolled beyond the leeway it is the watermark frozen
     * when the reader left the leeway — arrivals since then
     * are not claimed. Read toggle off = no claim at all
     * (presence still works, no auto-read).
     */
    private fun presenceSignal(state: PresenceState): PresenceSignal {
        if (!cachedSettings.value.encryption.readReceipts) {
            return PresenceSignal(state)
        }
        return if (rawWithinBottomLeeway) {
            PresenceSignal(
                state,
                ReadReceiptPolicy.readableWatermarkMs(_state.value.messages),
                ReadReceiptPolicy.newestReadableMessageId(_state.value.messages),
            )
        } else {
            PresenceSignal(state, frozenReadUpToMs, frozenE2eMessageId)
        }
    }

    /** Freezes the read claim at the newest readable message. */
    private fun captureFrozenReadClaim() {
        val watermark = ReadReceiptPolicy.readableWatermarkMs(_state.value.messages)
        if (watermark >= frozenReadUpToMs) {
            frozenReadUpToMs = watermark
            frozenE2eMessageId =
                ReadReceiptPolicy.newestReadableMessageId(_state.value.messages)
        }
    }

    /**
     * The screen's distance-from-bottom report. Within two
     * viewport heights is still bottom; beyond it is
     * scrolled. Transitions debounce
     * [PresencePolicy.STATE_DEBOUNCE_MS]: a quick scroll up
     * and back inside it cancels and sends nothing. The
     * frozen claim is captured when the leeway is left, but
     * only once the reader has actually been at the bottom
     * this episode (an anchored open scrolled up claims
     * nothing new).
     */
    fun onBottomDistanceChanged(
        isAtBottom: Boolean,
        scrolledPx: Float,
        viewportHeightPx: Int,
    ) {
        val within = PresencePolicy.withinBottomLeeway(
            isAtBottom,
            scrolledPx,
            viewportHeightPx,
        )
        if (within && viewportHeightPx > 0 && threadVisible) {
            bottomSeenThisEpisode = true
        }
        if (within == rawWithinBottomLeeway) return
        rawWithinBottomLeeway = within
        if (!within && bottomSeenThisEpisode) captureFrozenReadClaim()
        if (!threadVisible) {
            committedBottom = within
            return
        }
        if (within == committedBottom) {
            bottomTransitionJob?.cancel()
            bottomTransitionJob = null
            return
        }
        bottomTransitionJob?.cancel()
        bottomTransitionJob = viewModelScope.launch {
            delay(PresencePolicy.STATE_DEBOUNCE_MS)
            if (!threadVisible || rawWithinBottomLeeway == committedBottom) {
                return@launch
            }
            committedBottom = rawWithinBottomLeeway
            if (committedBottom) captureFrozenReadClaim()
            if (presenceActive && canSendPresence()) {
                if (sendPresenceNow(presenceSignal(committedPresenceState()))) {
                    presenceLastSentAtMs = System.currentTimeMillis()
                }
            }
        }
    }

    /**
     * Gate-restart (2026-12-14) — one bounded retry of
     * [startPresence] while the thread stays visible: at the
     * carrier cooldown's end when that is what refused us,
     * otherwise after [PRESENCE_RETRY_MS] for a transient
     * send failure. No retry is armed for the gates that
     * have their own restart triggers (presence toggle /
     * Carrier-safe via the settings collector, session via
     * the peer/group observers, blocked/Vault via the
     * conversation observer) — retrying those on a timer
     * would only wake the ViewModel to re-read a closed
     * gate. Leaving the thread cancels the retry
     * ([stopPresence] / [onVisibilityChanged]).
     */
    private fun schedulePresenceRetry() {
        if (!threadVisible || presenceActive) return
        val now = System.currentTimeMillis()
        val cooldownUntil = runCatching { carrierBlockStore.signalBlockedUntil(now) }
            .getOrDefault(0L)
        val delayMs = PresencePolicy.retryDelayMs(
            nowMs = now,
            cooldownUntilMs = cooldownUntil,
            canSend = canSendPresence(),
            retryMs = PRESENCE_RETRY_MS,
            slackMs = PRESENCE_RETRY_SLACK_MS,
        ) ?: return
        presenceRetryJob?.cancel()
        presenceRetryJob = viewModelScope.launch {
            delay(delayMs)
            if (threadVisible && !presenceActive) startPresence()
        }
    }

    /**
     * Round 67 — stops the presence signal: cancels the heartbeat
     * and sends STOP once, if a VIEWING is out. Called when the
     * thread stops being visible, and when the ViewModel clears.
     * A STOP launched from [onCleared] may be cancelled before it
     * runs — the receiver's 45 s active window is the safety net
     * there, and the last-seen timestamp keeps the header honest
     * either way.
     */
    private fun stopPresence(stopGrace: Boolean = false) {
        // A pending gate-restart retry dies with the episode,
        // even when no VIEWING ever went out. With stopGrace
        // the STOP is held by the singleton sender, so it
        // survives this ViewModel clearing on navigation and
        // a quick return cancels it there (+0 SMS). Without
        // it (gate close) the STOP goes now and cancels any
        // held one.
        presenceRetryJob?.cancel()
        presenceRetryJob = null
        bottomTransitionJob?.cancel()
        bottomTransitionJob = null
        committedBottom = rawWithinBottomLeeway
        if (!presenceActive) return
        presenceActive = false
        // Away carries the latest honest claim (frozen while
        // scrolled); a held packet keeps it (latest wins in
        // the sender if another leave updates it).
        sendPresenceNow(presenceSignal(PresenceState.Away), stopGrace = stopGrace)
    }

    /**
     * Flap grace (2026-12-16) — the thread stopped being
     * visible: hold the STOP for [PresencePolicy.STOP_GRACE_MS]
     * instead of sending it now. Navigating away (to
     * Diagnostics, say) and straight back used to pay STOP +
     * a fresh VIEWING + the fast-phase beats again, on every
     * device, every flap. During the grace the heartbeat
     * keeps its existing cadence (the episode is still live);
     * a return cancels the pending stop in [startPresence];
     * no return, and the STOP goes out once when the grace
     * ends. With no VIEWING out there is nothing to hold, so
     * the episode ends at once (retry cancelled) as before.
     */
    private fun schedulePresenceStopGrace() {
        if (!presenceActive) {
            stopPresence()
            return
        }
        bottomTransitionJob?.cancel()
        stopPresence(stopGrace = true)
    }

    /**
     * Round 67 — whether a presence packet may go out right now:
     * the toggle is on, and the thread has a live E2E session
     * (Relay-to-Relay, proven — a peer without a session has
     * not shown it runs Relay yet). Round 72 — groups: a group
     * thread needs the GROUP encrypted ([GroupEncryptionState
     * .Encrypted], every member ENCRYPTED + group-capable) —
     * the same "proven Relay" bar, per member. The toggle is
     * the ONLY user-facing gate: turning it off stops sending,
     * never showing (round 72, sending-only).
     */
    private fun canSendPresence(): Boolean {
        val conv = _state.value.conversation ?: return false
        // Deleted/blocked/left/vault threads earn no presence
        // (2026-12-12): a blocked or left group, a blocked 1:1,
        // and a Vault thread (viewing it is private) must never
        // ping the peer. A deleted conversation hydrates as
        // null above. Carrier-safe mode closes the gate too.
        val threadClosedToPresence = conv.blocked || conv.inVault ||
            conv.groupLeftAt != null || conv.groupBlockedAt != null
        if (threadClosedToPresence) return false
        if (!cachedSettings.value.encryption.presenceIndicators || cachedSettings.value.sending.carrierSafeMode) return false
        return if (conv.isGroup) {
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        } else {
            _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
        }
    }

    /**
     * Round 67 — one presence packet to this thread's peer, synchronously. Round 72 —
     * a tablet thread sends the `send_presence` frame to the hub instead
     * ([sendClientPresenceNow]); the debounce around it (VIEWING once, heartbeat,
     * STOP on leave / clear) is shared with this path.
     */
    private fun sendPresenceNow(
        signal: PresenceSignal,
        stopGrace: Boolean = false,
    ): Boolean {
        return if (_state.value.isClientMode) {
            sendClientPresenceNow(signal, stopGrace)
        } else {
            sendHubPresenceNow(signal, stopGrace)
        }
    }

    /**
     * Round 67 — the hub half of [sendPresenceNow], split out so
     * the client branch fits Detekt's ReturnCount cap: one
     * presence packet to this thread's peer, synchronously.
     * Round 72 — a group thread sends the group frame instead,
     * one data SMS per member, via [PresenceSender
     * .sendGroupPresence] — that call suspends (the group id
     * needs a member-list lookup), so it runs in [viewModelScope]
     * and this returns `true` optimistically (the heartbeat
     * re-sends every 20 s, so a failed group send is retried, not
     * lost). A STOP launched from [onCleared] may be cancelled
     * before it runs — the receiver's 45 s active window is the
     * safety net there.
     */
    private fun sendHubPresenceNow(
        signal: PresenceSignal,
        stopGrace: Boolean = false,
    ): Boolean {
        val conv = _state.value.conversation ?: return false
        val sender = runCatching { presenceEntryPoint() }.getOrNull()?.presenceSender()
            ?: return false
        return if (conv.isGroup) {
            sendGroupPresenceNow(conv, sender, signal, stopGrace)
        } else {
            sendPeerPresenceNow(conv, sender, signal, stopGrace)
        }
    }

    /** Round 72 — the group half of [sendHubPresenceNow] (async, optimistic `true`). */
    private fun sendGroupPresenceNow(
        conv: Conversation,
        sender: PresenceSender,
        signal: PresenceSignal,
        stopGrace: Boolean = false,
    ): Boolean {
        val viewing = signal.viewing
        val members = conv.addresses.map { it.raw }
        if (members.isEmpty()) return false
        // Synchronous in the singleton: this ViewModel may
        // clear before an async send could schedule/cancel.
        if (viewing) sender.cancelPendingGroupStop(members)
        if (!viewing && stopGrace) {
            return sender.scheduleGroupPresenceStop(
                members,
                cachedSettings.value.sending.defaultSubId,
                signal,
            )
        }
        viewModelScope.launch {
            val sent = runCatching {
                sender.sendGroupPresence(
                    members,
                    cachedSettings.value.sending.defaultSubId,
                    signal,
                )
            }.getOrDefault(false)
            // Round 73 — record the view when it went out (the
            // same moment the VIEWING is sent), so the boot
            // answer can report the real last-viewed time.
            if (viewing && sent) recordLastViewed(conv.id)
        }
        return true
    }

    /** Round 67 — the 1:1 half of [sendHubPresenceNow] (synchronous). */
    private fun sendPeerPresenceNow(
        conv: Conversation,
        sender: PresenceSender,
        signal: PresenceSignal,
        stopGrace: Boolean = false,
    ): Boolean {
        val viewing = signal.viewing
        val address = conv.takeIf { !it.isGroup }?.firstAddress?.normalized ?: return false
        val sent = runCatching {
            sender.sendPresence(
                address,
                cachedSettings.value.sending.defaultSubId,
                signal,
                stopGrace = stopGrace,
            )
        }.getOrDefault(false)
        // Round 73 — record the view when it went out (see
        // [sendGroupPresenceNow]).
        if (viewing && sent) recordLastViewed(conv.id)
        return sent
    }

    /**
     * Round 73 — records that this user viewed [conversationId]
     * now, in the last-viewed store (best-effort, fire-and-forget:
     * a failed entry-point resolution — JVM unit tests — or a
     * failed write only loses the cross-restart copy). The store
     * resolves through the presence entry point, like the sender
     * — the constructor is at the Detekt parameter cap, so the
     * store cannot ride it.
     */
    private fun recordLastViewed(conversationId: Long) {
        viewModelScope.launch {
            runCatching {
                presenceEntryPoint().lastViewedStore()
                    .record(conversationId, System.currentTimeMillis())
            }
        }
    }

    /**
     * Round 72 — tablet presence send: one `send_presence` frame
     * to the hub for this thread (VIEWING when [viewing] is true,
     * STOP when false), via [ClientPresenceSender]. The channel
     * send suspends, so it runs in [viewModelScope] and this
     * returns `true` optimistically, like the tablet typing path:
     * the heartbeat re-sends every 20 s, so a failed frame is
     * retried, not lost. NonCancellable so a STOP launched from
     * [onCleared] still lands after the scope starts closing —
     * the receiver's 45 s expiry is the fallback if the link is
     * already down, not the plan. A sender Hilt cannot serve
     * (JVM unit tests) reads as a failed send, so no VIEWING ever
     * goes out there.
     */
    private fun sendClientPresenceNow(
        signal: PresenceSignal,
        stopGrace: Boolean = false,
    ): Boolean {
        val sender = clientPresenceSenderOrNull() ?: return false
        if (signal.viewing) sender.cancelPendingStop(conversationId)
        if (!signal.viewing && stopGrace) {
            return sender.scheduleStop(conversationId, signal)
        }
        viewModelScope.launch(NonCancellable) {
            runCatching { sender.sendPresence(conversationId, signal) }
        }
        return true
    }

    /**
     * Round 68 — read receipts (send side): one receipt goes
     * out when the local mark-read lands ([scheduleDeferredMarkRead]
     * / [markReadNow]) — the moment the messages are actually
     * read, not when the thread merely opens. The "read up to"
     * watermark is `max(now, newest incoming message date in
     * the loaded window)`: `now` alone would miss messages
     * dated ahead of this clock (the peer's clock running fast),
     * and the window loads newest-first, so its newest incoming
     * date is the thread's newest. A receipt only goes out when
     * the watermark is higher than the last one sent
     * ([readReceiptLastSentUpToMs]) — opening the thread with
     * nothing new to report sends nothing. Best-effort: a
     * failed send leaves the watermark unrecorded, so the next
     * mark-read episode retries with a newer one. Round 69 —
     * groups send too: the group frame goes out asynchronously
     * ([sendGroupReadReceiptNow] — the group id needs a
     * member-list lookup), and the watermark is recorded only
     * when that send succeeds. Round 70 — the watermark and
     * dedup now live in [ReadReceiptPolicy] (same numbers, same
     * behaviour); the leave path is separate
     * ([maybeSendLeaveReadReceipt]). Round 71 item 3 — in client
     * mode the 1:1 receipt rides a `send_read_receipt` frame to
     * the hub ([sendClientReadReceiptNow]) instead of a data SMS;
     * Gap 4c — groups ride a `send_group_read_receipt` frame
     * the same way (the hub drops a group on the 1:1 frame).
     */
    /**
     * Whether presence state packets already carry the read
     * claim, making standalone 0x07/0x08 receipts redundant:
     * presence on AND read receipts on. Presence off falls
     * back to open/leave receipts (never per-text).
     */
    private fun presenceCarriesReadClaim(): Boolean =
        cachedSettings.value.encryption.presenceIndicators &&
            cachedSettings.value.encryption.readReceipts

    private fun maybeSendReadReceipt(incomingWhileViewing: Boolean = false) {
        // Presence on: the state packets carry the claim.
        // Presence off: an arrival while viewing earns no
        // receipt of its own — the leave receipt batches it.
        if (presenceCarriesReadClaim() || incomingWhileViewing || !canSendReadReceipt()) return
        // Honest watermark: newest READABLE incoming only,
        // frozen while scrolled beyond the leeway (the same
        // claim a presence packet would carry).
        val claim = presenceSignal(PresenceState.Away)
        val readUpToMs = claim.readUpToMs
        if (readUpToMs <= 0L ||
            !ReadReceiptPolicy.shouldSend(readUpToMs, readReceiptLastSentUpToMs)
        ) {
            return
        }
        val conv = _state.value.conversation ?: return
        // One if/else chain, not a return per branch — Detekt's
        // ReturnCount threshold is 4 and the group + client-mode
        // branches would each add one. Round 71 item 3 — a linked
        // device has no radio: the receipt rides a
        // `send_read_receipt` frame to the hub instead (async,
        // watermark recorded on success — the same shape as the
        // group send below).
        if (conv.isGroup) {
            sendGroupReadReceiptNow(readUpToMs, claim.e2eMessageId)
        } else if (_state.value.isClientMode) {
            sendClientReadReceiptNow(readUpToMs)
        } else if (sendReadReceiptNow(readUpToMs, claim.e2eMessageId)) {
            readReceiptLastSentUpToMs = readUpToMs
        }
    }

    /**
     * Round 70 — the LEAVE receipt (Kristin's read-receipt
     * redesign, part (b)): one receipt when the reader leaves
     * the thread screen, covering everything read up to the
     * leave — INCLUDING a message that arrived while the reader
     * was already viewing. The open receipt
     * ([maybeSendReadReceipt], fired by the deferred mark-read)
     * cannot cover those: it went out before they arrived, and
     * the old leave path ([markReadNow]) never sent a receipt
     * once the episode had already marked read — so the
     * latecomer stayed "Delivered" on the sender's phone even
     * after the reader replied to it.
     *
     * The send is gated on the newest incoming date having moved
     * past the last sent watermark
     * ([ReadReceiptPolicy.hasNewIncomingSince]) — NOT on the
     * watermark itself, which carries `now` and so advances on
     * every leave even when nothing arrived. Without that gate
     * every leave would spam a duplicate receipt. When nothing
     * new arrived, the open receipt already made the reads
     * durable and leaving sends nothing. When the send fails,
     * the watermark stays unrecorded, so the next episode
     * retries.
     *
     * Called synchronously from [onVisibilityChanged] (and, as a
     * backup, [onCleared]): the 1:1 send is synchronous, so it
     * lands before the screen goes away; the group send launches
     * in [viewModelScope] as before ([sendGroupReadReceiptNow]).
     */
    private fun maybeSendLeaveReadReceipt() {
        if (presenceCarriesReadClaim()) return
        if (!canSendReadReceipt()) return
        val newestIncoming = presenceSignal(PresenceState.Away).readUpToMs
        if (newestIncoming <= 0L) return
        if (!ReadReceiptPolicy.hasNewIncomingSince(newestIncoming, readReceiptLastSentUpToMs)) return
        maybeSendReadReceipt()
    }

    /**
     * Round 68 — whether a read receipt may go out right now:
     * the (separate) toggle is on, and the thread has a live
     * E2E session (Relay-to-Relay, proven — a peer without a
     * session has not shown it runs Relay yet). Round 69 —
     * groups: a group thread needs the GROUP encrypted
     * ([GroupEncryptionState.Encrypted], every member ENCRYPTED
     * + group-capable) — the same "proven Relay" bar, per
     * member (mirrors [canSendTyping]).
     */
    private fun canSendReadReceipt(): Boolean {
        val conv = _state.value.conversation ?: return false
        if (!cachedSettings.value.encryption.readReceipts || cachedSettings.value.sending.carrierSafeMode) return false
        return if (conv.isGroup) {
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        } else {
            _state.value.e2ePeerState == E2ePeerState.ENCRYPTED
        }
    }

    /** Round 68 — one read-receipt packet to this thread's peer, synchronously. */
    private fun sendReadReceiptNow(readUpToMs: Long, e2eMessageId: String?): Boolean {
        val conv = _state.value.conversation ?: return false
        val address = conv.takeIf { !it.isGroup }?.firstAddress?.normalized ?: return false
        val sender = runCatching { e2eEntryPoint() }.getOrNull()?.readReceiptSender()
            ?: return false
        return runCatching {
            sender.sendReadReceipt(
                address,
                cachedSettings.value.sending.defaultSubId,
                readUpToMs,
                e2eMessageId = e2eMessageId,
            )
        }.getOrDefault(false)
    }

    /** Dismisses the rescue-failed banner for the open incident. */
    fun dismissRescueBanner() {
        val incidentAt = _state.value.e2eRescueIncidentAtMs ?: return
        val address = _state.value.conversation
            ?.takeIf { !it.isGroup }?.firstAddress?.normalized ?: return
        runCatching {
            e2eEntryPoint().probeManager()
                .dismissRescueBanner(address, incidentAt)
        }
        _state.update { it.copy(e2eRescueBannerDismissed = true) }
    }

    /**
     * Round 71 item 3 — one read receipt to the hub for this 1:1
     * thread: the `send_read_receipt` frame (the desktop's shape —
     * hub conversation id + `read_up_to` watermark), sent
     * fire-and-forget through the client write-back sender (the
     * phone answers nothing either way and re-gates it with its
     * own toggle + live session). Async like
     * [sendGroupReadReceiptNow]: the watermark is recorded only
     * when the frame goes out, so a failed send retries on the
     * next mark-read episode. A launch cancelled before it runs
     * (e.g. from `onCleared`) leaves it unrecorded too. The
     * sender is null when Hilt cannot serve it (JVM unit tests
     * with a mocked context) — the receipt is simply not sent.
     */
    private fun sendClientReadReceiptNow(readUpToMs: Long) {
        viewModelScope.launch {
            val sender = clientActionSenderOrNull() ?: return@launch
            val sent = runCatching {
                sender.sendReadReceipt(conversationId, readUpToMs)
            }.getOrDefault(false)
            if (sent) readReceiptLastSentUpToMs = readUpToMs
        }
    }

    /**
     * Round 69 — one group read receipt to every member of this
     * group thread, asynchronously: the group send suspends (the
     * group id needs a member-list lookup), so it runs in
     * [viewModelScope] and the watermark is recorded only when
     * the send succeeds — a failed send leaves it unrecorded,
     * so the next mark-read episode retries. A second episode
     * landing while this send is still in flight passes the
     * dedup check and sends again: the receipt is idempotent,
     * so the duplicate is harmless. A launch cancelled before
     * it runs (e.g. from `onCleared`) leaves the watermark
     * unrecorded too, so the next mark-read episode retries
     * with a newer one. Gap 4c — in client mode the receipt
     * rides a `send_group_read_receipt` frame to the hub
     * instead of a data SMS (the same shape as
     * [sendClientReadReceiptNow]: fire-and-forget, watermark
     * recorded only when the frame goes out); in hub mode the
     * local [com.relay.sms.e2e.ReadReceiptSender] path below
     * is unchanged.
     */
    private fun sendGroupReadReceiptNow(readUpToMs: Long, e2eMessageId: String?) {
        val conv = _state.value.conversation ?: return
        val members = conv.takeIf { it.isGroup }?.addresses?.map { it.raw }.orEmpty()
        if (members.isEmpty()) return
        if (_state.value.isClientMode) {
            viewModelScope.launch {
                val sender = clientActionSenderOrNull() ?: return@launch
                val sent = runCatching {
                    sender.sendGroupReadReceipt(conversationId, readUpToMs)
                }.getOrDefault(false)
                if (sent) readReceiptLastSentUpToMs = readUpToMs
            }
        } else {
            val sender = runCatching { e2eEntryPoint() }.getOrNull()?.readReceiptSender()
                ?: return
            viewModelScope.launch {
                val sent = runCatching {
                    sender.sendGroupReadReceipt(
                        members,
                        cachedSettings.value.sending.defaultSubId,
                        readUpToMs,
                        e2eMessageId = e2eMessageId,
                    )
                }.getOrDefault(false)
                if (sent) readReceiptLastSentUpToMs = readUpToMs
            }
        }
    }

    /**
     * v1.28.3 (F22) — efface le brouillon UNIQUEMENT s'il est encore celui qui a été envoyé.
     *
     * Le chemin des pièces jointes prenait déjà cette précaution pour elles (« filter, not
     * wipe », audit M2 v1.3.4) — mais la même mise à jour écrivait `draft = ""` sans condition,
     * juste à côté. Le texte n'avait pas eu le traitement que la pièce jointe avait reçu, et un
     * message commencé pendant l'envoi précédent disparaissait, de l'écran ET de la base.
     */
    private suspend fun effacerBrouillonSiIntact(revisionEnvoyee: Long) {
        if (draftRevision != revisionEnvoyee) return
        _state.update { it.copy(draft = "", segments = segCounter.count("")) }
        repo.setDraft(conversationId, null)
    }

    /**
     * E2E — whether this text-only send is too long to go out encrypted
     * (design §3.2: 8,000 characters — the fragment budget). MMS is
     * never encrypted, so attachments skip the cap; plain threads do
     * too. The use case enforces the same cap; the composer refuses
     * first, with the UI message. Round 49: a group in the Encrypted
     * state is under the same cap (group media stays plain, so an
     * attachment still skips it).
     */
    private fun isTooLongForEncrypted(body: String, hasAttachments: Boolean): Boolean {
        val encrypted = _state.value.e2ePeerState == E2ePeerState.ENCRYPTED ||
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        return encrypted && !hasAttachments && E2eWireFormat.plaintextExceedsCap(body)
    }

    /** E2E — the "Too long to send encrypted" refusal (red snackbar). */
    private fun refuseTooLongEncrypted() {
        _events.tryEmit(
            Event.ShowSnackbar(
                context.getString(com.relay.sms.R.string.e2e_too_long),
                isError = true,
            ),
        )
    }

    /**
     * Vault expiry policy (Kristin, 2026-12-12): free users can see a
     * Vault conversation and move it out, but cannot message inside
     * it. Every outbound path checks this; the composer is replaced
     * by a notice in the UI, this is the enforcement behind it.
     */
    private fun vaultMessageBlocked(): Boolean =
        !VaultAccessPolicy.canMessage(
            inVault = _state.value.conversation?.inVault == true,
            entitlement = ProEntitlement.current,
        )

    fun send() {
        if (vaultMessageBlocked()) return
        val body = _state.value.draft.trim()
        val hasAttachments = _state.value.pendingAttachments.isNotEmpty()
        // v1.3.4 — 3 chemins :
        //   (a) PJ stagées + texte optionnel → 1 MMS multipart via dispatchPendingAttachments
        //   (b) texte seul → flow SMS classique (avec confirm dialog si broadcast multi-dest)
        //   (c) rien → no-op
        if (!hasAttachments && body.isEmpty()) return
        // v1.26.1 (audit H7) — garde en vol, calqué sur celui du chemin vocal. Sans lui, un
        // double appui rapide produisait deux SMS (ou deux MMS) réellement envoyés et facturés.
        if (_state.value.isSending) return
        refreshPresenceOnActivity()
        // E2E — a text-only send over 8,000 characters is refused in
        // the composer (the use case enforces the same cap; this is the
        // UI message). Refused BEFORE the confirm dialog: asking first
        // would promise a send that cannot happen.
        if (isTooLongForEncrypted(body, hasAttachments)) {
            refuseTooLongEncrypted()
            return
        }
        viewModelScope.launch {
            // v1.28.3 (F30) — la confirmation se lit AVANT de router, pour les deux chemins.
            //
            // Le réglage s'appelle `confirmBeforeBroadcast` en interne mais s'affiche
            // « Confirmer avant l'envoi » (`settings_confirm_broadcast`), il vaut `true` par
            // défaut, et le texte comme le vocal le respectent. Le média, lui, sortait de la
            // fonction avant même que le réglage soit lu : l'envoi le plus coûteux et le plus
            // difficile à rattraper était le seul à partir sans être confirmé.
            val confirm = cachedSettings.value.sending.confirmBeforeBroadcast
            if (hasAttachments) {
                if (confirm) {
                    pendingStickerConfirm = null
                    _state.update {
                        it.copy(
                            pendingAttachmentSend = true,
                            pendingStickerSend = false,
                        )
                    }
                } else {
                    dispatchPendingAttachments()
                }
                return@launch
            }
            if (confirm) {
                _state.update { it.copy(pendingSend = body) }
            } else {
                doSend(body)
            }
        }
    }

    /**
     * v1.28.3 (F30) — l'utilisateur accepte l'envoi des pièces jointes en attente.
     *
     * Jumeau de [confirmPendingSend] pour le chemin média. L'instantané confirmé est la liste
     * `pendingAttachments` telle qu'elle est au moment du dispatch, que
     * [dispatchPendingAttachments] capture déjà (audit M2 v1.3.4).
     */
    fun confirmPendingAttachmentSend() {
        _state.update {
            it.copy(pendingAttachmentSend = false, pendingStickerSend = false)
        }
        // A sticker tap held for confirmation sends only itself;
        // the staged attachments/draft are not part of it.
        pendingStickerConfirm?.let { action ->
            pendingStickerConfirm = null
            action()
            return
        }
        if (_state.value.isSending) return
        viewModelScope.launch { dispatchPendingAttachments() }
    }

    /** v1.28.3 (F30) — l'utilisateur refuse : rien ne part, les pièces jointes restent stagées. */
    fun cancelPendingAttachmentSend() {
        pendingStickerConfirm = null
        _state.update {
            it.copy(pendingAttachmentSend = false, pendingStickerSend = false)
        }
    }

    /** Called from the UI when the user accepts the "Send this message?" confirmation. */
    fun confirmPendingSend() {
        val body = _state.value.pendingSend ?: return
        _state.update { it.copy(pendingSend = null) }
        viewModelScope.launch { doSend(body) }
    }

    /** Dismisses the pending-send confirmation without sending. */
    fun cancelPendingSend() {
        _state.update { it.copy(pendingSend = null) }
    }

    /**
     * v1.15.1 — Programme l'envoi du draft courant pour une date/heure future. Le draft est
     * vidé après scheduling réussi (cohérent avec le comportement `send()` standard) ; l'user
     * peut consulter / annuler depuis Settings → Messages programmés.
     *
     * Le draft est validé non-vide ET la date est validée future côté Use Case. En cas d'échec,
     * un Event.ShowSnackbar(isError=true) est émis vers la View.
     *
     * Round 32 — [bodyOverride] programme un autre texte que le draft (le
     * panneau latéral, dont le brouillon est vide : l'utilisateur tape son
     * message dans l'étape dédiée). Le draft n'est alors ni lu ni vidé.
     */
    fun scheduleSend(
        epochMillis: Long,
        bodyOverride: String? = null,
        // Relay Pro — the repeat picked in the schedule dialog
        // (null or "does not repeat" = one-time, free), custom
        // interval / weekdays / end included. The monthly anchor
        // day is the first send's day; the use case gates Pro.
        recurrence: com.relay.sms.domain.scheduler.RecurrenceSelection? = null,
    ) {
        if (vaultMessageBlocked()) return
        val body = (bodyOverride ?: _state.value.draft).trim()
        // v1.28.3 (F29) — un MMS programmé sans légende est LÉGITIME, et trois couches sur
        // quatre le savaient déjà.
        //
        // L'écran active « Programmer » dès qu'il y a du texte OU une pièce jointe
        // (`ThreadScreen.canSchedule`), `ScheduledMessageRepositoryImpl` applique exactement la
        // même règle, et `ScheduleMessageUseCase` ne contrôle pas le corps du tout. Seul ce
        // garde-ci exigeait encore du texte — vestige d'un planificateur qui ne savait envoyer
        // que du texte, comme le dit le commentaire du repository. L'utilisateur qui joignait une
        // photo sans légende parcourait donc le sélecteur de date PUIS celui d'heure avant de se
        // voir refuser « Écrivez un message avant de programmer ».
        if (body.isEmpty() && _state.value.pendingAttachments.isEmpty()) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.thread_schedule_empty_body),
                    isError = true,
                ),
            )
            return
        }
        if (epochMillis <= System.currentTimeMillis()) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.thread_schedule_invalid_past),
                    isError = true,
                ),
            )
            return
        }
        // E2E — the same 8,000-character refusal as the immediate send:
        // a scheduled message that cannot go out encrypted must be
        // refused now, not fail silently at fire time.
        if (isTooLongForEncrypted(body, _state.value.pendingAttachments.isNotEmpty())) {
            refuseTooLongEncrypted()
            return
        }
        viewModelScope.launch {
            val pending = _state.value.pendingAttachments
            val revisionEnvoyee = draftRevision
            if (scheduleInternal(epochMillis, bodyOverride, recurrence) == null) {
                _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(com.relay.sms.R.string.thread_schedule_failed),
                        isError = true,
                    ),
                )
                return@launch
            }
            // Vide le draft ET les pieces jointes retenues : elles appartiennent
            // desormais a l'envoi programme. Les laisser dans le composeur ferait croire
            // qu'elles sont encore a envoyer, et un envoi immediat les expedierait une
            // seconde fois.
            _state.update { it.copy(pendingAttachments = it.pendingAttachments - pending.toSet()) }
            // v1.28.3 (F22) — même garde que sur les deux chemins d'envoi : la fenêtre
            // est plus étroite ici (aucune attente radio), mais le motif est le même et
            // il ne doit pas rester un chemin qui efface sans regarder.
            // Round 32 — avec un bodyOverride, le draft n'a pas servi : on ne l'efface pas.
            if (bodyOverride == null) {
                effacerBrouillonSiIntact(revisionEnvoyee)
                // Scheduled: no message arriving yet, STOP stays.
                stopTyping()
            }
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.thread_schedule_success),
                ),
            )
        }
    }

    /**
     * Round 62 — the shared scheduling core for [scheduleSend] and the
     * delayed send: persists the message via [scheduleMessage] and
     * returns the scheduled row id, or null when it fails (no
     * conversation yet, no recipients, or the use case refused). The
     * caller owns the UI side effects — the scheduled path clears the
     * draft and staged attachments and shows a success snackbar, while
     * the delayed path records the banner instead.
     */
    private suspend fun scheduleInternal(
        epochMillis: Long,
        bodyOverride: String?,
        recurrence: com.relay.sms.domain.scheduler.RecurrenceSelection? = null,
    ): Long? {
        val body = (bodyOverride ?: _state.value.draft).trim()
        val conv = _state.value.conversation ?: return null
        // Les destinataires sont ceux de la conversation courante (cohérent avec sendSms).
        // `conv.addresses` est la liste normalisée.
        val recipients = conv.addresses
        if (recipients.isEmpty()) return null
        val effectiveSubId = cachedSettings.value.sending.defaultSubId
        // v1.26.0 — les pieces jointes en attente partent AVEC l'envoi programme.
        //
        // Elles etaient purement ignorees : on pouvait joindre une photo, programmer, et
        // seul le texte partait a l'heure dite — la photo restant dans le composeur, ce qui
        // laissait croire qu'elle suivrait. `ScheduleMessageUseCase` les rend durables avant
        // d'enregistrer, sans quoi le fichier aurait disparu bien avant l'echeance.
        val pending = _state.value.pendingAttachments
        val payloads = pending.map { p ->
            // Item 9 — the picked file's display name rides along,
            // so the durable copy keeps the original filename.
            SendMediaMmsUseCase.AttachmentPayload(
                file = p.file,
                mimeType = p.mimeType,
                displayName = p.displayName,
            )
        }
        val r = scheduleMessage(
            conversationId = conversationId,
            addresses = recipients,
            body = body,
            whenEpochMillis = epochMillis,
            subId = effectiveSubId,
            attachments = payloads,
            recurrence = recurrence?.toRule(
                epochMillis,
                java.time.ZoneId.systemDefault(),
            ),
        )
        return (r as? Outcome.Success)?.value
    }

    /**
     * Round 62 — delayed sending: schedules the send for `now + delay`
     * (`SendingSettings.sendDelaySeconds`) via [scheduleInternal] and
     * records it in [UiState.delayedSend] for the banner. The draft
     * (and staged attachments) are cleared once scheduled — they
     * belong to the scheduled send now, like in [scheduleSend]. The
     * banner clears itself at fire time; cancelling goes through
     * [cancelDelayedSend].
     *
     * Known limits (same as the scheduled path it rides on): the
     * reply-to quote is dropped (ScheduleMessageUseCase carries no
     * reply target), and cancelling a delayed MMS restores the text
     * but not the attachments (the cancel use case deletes the
     * scheduled send's files).
     */
    private suspend fun sendDelayed(body: String) {
        val delaySeconds = cachedSettings.value.sending.sendDelaySeconds
        val fireAt = System.currentTimeMillis() + delaySeconds * 1000L
        val revisionEnvoyee = draftRevision
        val pending = _state.value.pendingAttachments
        val id = scheduleInternal(fireAt, body)
        if (id == null) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.thread_schedule_failed),
                    isError = true,
                ),
            )
            return
        }
        _state.update {
            it.copy(
                pendingAttachments = it.pendingAttachments - pending.toSet(),
                delayedSend = DelayedSend(id = id, fireAtMillis = fireAt, body = body),
            )
        }
        effacerBrouillonSiIntact(revisionEnvoyee)
        // Round 62 — the draft is gone: the typing signal stops.
        stopTyping()
        // The banner clears itself when the message fires; the job only
        // clears if the state still holds THIS send — a newer delayed send
        // replaces the banner, and the worker fires the older one without it.
        delayedSendClearJob?.cancel()
        delayedSendClearJob = viewModelScope.launch {
            delay(fireAt - System.currentTimeMillis())
            _state.update { if (it.delayedSend?.id == id) it.copy(delayedSend = null) else it }
        }
    }

    /**
     * Round 62 — cancels a delayed send inside its window: the
     * scheduled row is cancelled (same use case as Settings →
     * Scheduled messages) and the text goes back to the composer, so
     * the message can be edited and re-sent — the "edit during the
     * window" half of delayed sending. If the worker already claimed
     * the send, the cancel reports false and the text is NOT restored
     * (the message is already going out).
     */
    fun cancelDelayedSend() {
        val delayed = _state.value.delayedSend ?: return
        delayedSendClearJob?.cancel()
        delayedSendClearJob = null
        _state.update { it.copy(delayedSend = null) }
        viewModelScope.launch {
            val outcome = cancelScheduled(delayed.id)
            val cancelled = (outcome as? Outcome.Success)?.value == true
            if (cancelled) {
                // Restores the text without starting the typing
                // signal (no keystroke — see [updateDraftInternal]).
                updateDraftInternal(delayed.body, notifyTyping = false)
                _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(com.relay.sms.R.string.thread_delayed_send_cancelled),
                    ),
                )
            } else {
                // Already in flight (or the cancel failed): the message
                // goes out; saying "cancelled" would lie.
                _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(com.relay.sms.R.string.thread_schedule_failed),
                        isError = true,
                    ),
                )
            }
        }
    }

    /**
     * Round 71 item 21 — cancels an inline scheduled message from
     * its Cancel pill: the same use case as Settings → Scheduled
     * messages (and the delayed-send banner), so in client mode
     * the `cancel_scheduled` frame goes first and a failed send
     * leaves the row pending. No confirm dialog — the pill is the
     * confirmation, like the banner's Cancel — and no success
     * snackbar: the bubble disappearing is the feedback. A refused
     * cancel (already claimed by the worker) or a failed one says
     * so instead of silently leaving the bubble in place.
     */
    fun cancelScheduledMessage(id: Long) {
        viewModelScope.launch {
            val outcome = cancelScheduled(id)
            val cancelled = (outcome as? Outcome.Success)?.value == true
            if (!cancelled) {
                val res = if (outcome is Outcome.Failure) {
                    com.relay.sms.R.string.thread_schedule_failed
                } else {
                    com.relay.sms.R.string.scheduled_cancel_too_late
                }
                _events.tryEmit(
                    Event.ShowSnackbar(context.getString(res), isError = true),
                )
            }
        }
    }

    /**
     * Round 32 — Details panel: flips this conversation's mute. Same
     * toggle as the list's long-press menu (client mode goes through
     * the `set_muted` frame, like the pin toggle).
     */
    fun toggleMute() {
        viewModelScope.launch {
            val conv = _state.value.conversation ?: return@launch
            toggleConvState.setMuted(conv.id, !conv.muted)
        }
    }

    /**
     * Disappearing messages — applies a picked timer (`null` =
     * Off). [encrypted] is the thread screen's read of the
     * conversation (1:1 ENCRYPTED, or an encrypted group): an
     * encrypted change goes through the E2E setting manager, so
     * both sides move together, and a refusal changes nothing
     * locally — [Event.DisappearingUpdateNeeded] when the peer
     * cannot receive it yet, [Event.DisappearingFailed] when the
     * send failed (or the manager reports the conversation is no
     * longer encrypted, so the user re-picks through the
     * not-encrypted warning instead of silently going local). A
     * not-encrypted change is local-only, written straight to the
     * repository; the screen has already shown the warning for a
     * timer being turned on. Client mode (a linked tablet) sends
     * the pick to the hub instead (`set_disappearing_timer`) and
     * awaits its verdict: the hub runs this same path, nothing
     * is applied locally first, the hub's `conversation_updated`
     * carries the new timer back, and a refusal shows the same
     * dialogs as the phone's — the screen has likewise already
     * shown the not-encrypted warning client-side.
     */
    fun setDisappearingDuration(timerMs: Long?, encrypted: Boolean) {
        viewModelScope.launch {
            val conv = _state.value.conversation ?: return@launch
            if (_state.value.isClientMode) {
                val outcome = toggleConvState.setDisappearingTimerClient(
                    conv.id,
                    timerMs ?: 0L,
                )
                if (outcome is Outcome.Failure) {
                    val code = (outcome.error as? AppError.Validation)?.message
                    if (code == "peer_not_capable") {
                        _events.tryEmit(Event.DisappearingUpdateNeeded)
                    } else {
                        _events.tryEmit(Event.DisappearingFailed)
                    }
                }
                return@launch
            }
            if (!encrypted) {
                repo.setDisappearingTimer(
                    conv.id,
                    timerMs,
                    System.currentTimeMillis(),
                )
                refreshDisappearingSchedule()
                return@launch
            }
            val result = runCatching {
                e2eEntryPoint().disappearingSettingManager()
                    .setTimerEncrypted(conv.id, timerMs)
            }.getOrNull()
            when (result) {
                DisappearingSettingManager.Result.Applied -> Unit
                DisappearingSettingManager.Result.PeerNotCapable ->
                    _events.tryEmit(Event.DisappearingUpdateNeeded)
                DisappearingSettingManager.Result.NotEncrypted,
                DisappearingSettingManager.Result.SendFailed,
                null,
                -> _events.tryEmit(Event.DisappearingFailed)
            }
        }
    }

    /**
     * Round 55 — the first-map-tap sheet's choice: save the provider
     * and mark it explicitly chosen, so the sheet never shows again.
     */
    fun setMapsProvider(provider: com.relay.sms.domain.settings.MapsProvider) {
        viewModelScope.launch {
            settings.update {
                it.copy(
                    smartActions = it.smartActions.copy(
                        mapsProvider = provider,
                        mapsProviderAsked = true,
                        // Round 57 — the sync write marker, like the
                        // Settings pick: a local choice stamps "now".
                        mapsProviderUpdatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /**
     * Round 55 — the first-map-tap sheet dismissed without choosing:
     * mark the provider as asked (the sheet never re-prompts) without
     * changing the provider itself.
     */
    fun markMapsProviderAsked() {
        viewModelScope.launch {
            settings.update {
                it.copy(
                    smartActions = it.smartActions.copy(mapsProviderAsked = true),
                )
            }
        }
    }

    private suspend fun doSend(body: String) {
        // Round 62 — delayed sending: when the setting is on, the
        // send waits out its delay window instead of going out now
        // ([sendDelayed]). The reply target is dropped (the scheduled
        // path carries no quote); everything else — the too-long
        // refusal, the confirm dialog — already happened upstream in
        // [send] / [confirmPendingSend].
        if (cachedSettings.value.sending.sendDelaySeconds > 0) {
            sendDelayed(body)
            return
        }
        val conv = _state.value.conversation ?: return
        val replyTarget = _state.value.replyingTo
        val replyTargetId = replyTarget?.id
        // Item 7 — the reply snapshot for the wire (visible block
        // / encrypted envelope): the armed target's sender + text.
        val replyQuote = replyTarget?.let { ReplyQuote(senderAddress = it.address, text = it.body) }
        // v1.28.3 (F22) — capturée AVANT l'envoi : c'est elle qui dira, au retour, si le
        // brouillon affiché est encore celui qu'on vient d'expédier.
        val revisionEnvoyee = draftRevision
        // Optimistic composer: the draft (and the reply target it
        // belongs to) clear NOW, not when the dispatch returns —
        // an encrypted send encrypts, fragments and fans out before
        // it returns, and the composer used to sit on the sent text
        // for that whole window while the bubble waited. Only when
        // the composer still holds THIS body (a confirm dialog may
        // have let the user edit past it — that newer draft is not
        // ours to clear). A failure restores both below, so the
        // failure semantics stay: nothing is lost that the old
        // clear-on-success kept, unless the user typed a new draft
        // over the cleared one meanwhile (the FAILED bubble then
        // holds the text for the radio/encrypt failures).
        val optimisticCleared = _state.value.draft.trim() == body
        _state.update {
            it.copy(
                isSending = true,
                replyingTo = if (it.replyingTo?.id == replyTargetId) null else it.replyingTo,
            )
        }
        if (optimisticCleared) {
            effacerBrouillonSiIntact(revisionEnvoyee)
            // Message going out: no typing STOP (2026-12-22).
            clearTypingAfterSend()
        }
        try {
            // v1.26.1 (audit H8) — l'envoi ne doit PLUS pouvoir être annulé à mi-parcours.
            //
            // `SendSmsUseCase` enchaîne, par destinataire : insertion dans `content://sms`
            // (suspend), miroir Room (`withContext(io)` + transaction, suspend), puis l'appel
            // NON suspend à `SmsManager`. `withContext` est un point d'annulation à l'entrée ET
            // à la sortie : si l'utilisateur tapait « Envoyer » puis revenait en arrière — geste
            // que l'écran encourage, il masque le clavier juste après — `onCleared()` annulait
            // `viewModelScope` et la troisième étape n'était JAMAIS exécutée. Résultat : une
            // ligne « envoyée » visible dans les autres applications SMS, une ligne `PENDING`
            // chez nous, et AUCUN SMS parti — que le chien de garde basculait en échec quinze
            // minutes plus tard, sans cause visible.
            //
            // The dispatch also runs on [io], not Main: encrypting,
            // the fragment system-store writes and the SmsManager
            // calls are synchronous work that used to block the main
            // thread for the whole encrypted send — the PENDING
            // mirror row was already written, but Main could not
            // paint the bubble until the dispatch returned.
            val res = withContext(NonCancellable + io) {
                // v1.28.4 — le routeur decide : MMS de groupe si le reglage est actif et que
                // la conversation est un groupe, SMS sinon (cf. [EnvoyerMessageUseCase]).
                // Client mode C3 — the local conversation id lets the
                // wire branch resolve the hub conversation directly.
                envoyer.invoke(
                    conv.addresses,
                    body,
                    replyToMessageId = replyTargetId,
                    replyQuote = replyQuote,
                    conversationId = conversationId,
                )
            }
            when (res) {
                is Outcome.Success -> {
                    // The draft and reply target already cleared
                    // optimistically above; a draft the user edited
                    // past the confirm dialog was never cleared and
                    // stays theirs.
                    // v1.28.3 (F21) — un envoi PARTIEL ne peut plus passer pour un envoi réussi.
                    //
                    // `Outcome.Success` était rendu dès qu'UN destinataire avait été remis à la
                    // pile. Sur un envoi à plusieurs, le brouillon s'effaçait et l'écran ne
                    // disait rien — alors que les bulles en échec, SMS n'ayant pas de vrai
                    // groupe, vivent chacune dans la conversation individuelle de son
                    // destinataire, c'est-à-dire là où l'expéditeur n'allait pas regarder.
                    val rapport = res.value
                    if (!rapport.isComplete) {
                        _events.tryEmit(
                            Event.PartialSend(
                                sent = rapport.dispatched.size,
                                failed = rapport.failed.size,
                                blocked = rapport.blocked.size,
                            ),
                        )
                    }
                }
                is Outcome.Failure -> {
                    // Restore the optimistically cleared draft (and
                    // reply target) when the composer is still
                    // empty — the failure keeps the text editable,
                    // exactly as clear-on-success did. A new draft
                    // typed meanwhile is never clobbered.
                    if (optimisticCleared && _state.value.draft.isBlank()) {
                        _state.update {
                            it.copy(
                                draft = body,
                                segments = segCounter.count(body),
                                replyingTo = it.replyingTo ?: replyTarget,
                            )
                        }
                        repo.setDraft(conversationId, body)
                    } else if (_state.value.replyingTo == null) {
                        _state.update { it.copy(replyingTo = replyTarget) }
                    }
                    _events.tryEmit(Event.SendError(res.error))
                }
            }
        } finally {
            _state.update { it.copy(isSending = false) }
        }
    }

    /**
     * Arms a contextual reply (#8). The picked message stays visible above the composer until
     * the user sends or cancels. Calling twice with different targets overwrites the previous
     * target — there is no "stack of replies", at most one is pending at any time.
     */
    fun startReply(message: Message) {
        _state.update { it.copy(replyingTo = message) }
    }

    /** Drops the pending reply target without sending. Idempotent. */
    fun cancelReply() {
        if (_state.value.replyingTo == null) return
        _state.update { it.copy(replyingTo = null) }
    }

    /**
     * v1.3.0 — pose / change / retire la réaction emoji locale d'un message. Le badge sur la
     * bulle se met à jour automatiquement via le Flow d'observation de la conversation.
     *
     * v1.3.1 — si la préférence [com.relay.sms.domain.settings.SendingSettings
     * .sendReactionsToRecipient] est activée, on prévient le correspondant par SMS :
     * **première pose** ([SetReactionResult.First] : null → emoji), **changement**
     * ([SetReactionResult.Changed] : A → B, dispatché depuis v1.4.1 — l'utilisateur
     * change légitimement d'avis et le correspondant doit voir le nouvel emoji) et
     * **retrait** ([SetReactionResult.Removed] : emoji → null, dispatché comme
     * `Removed a like from "…"` — Apple et Google ont tous deux une forme de
     * retrait sur le fil). Feedback round 5 — l'envoi est immédiat, sans
     * dialog de confirmation : la réaction part en SMS dès qu'elle est
     * posée, changée ou retirée (tant que [SendingSettings.sendReactionsToRecipient]
     * est activée). Voir KDoc [ConversationRepository.setReaction] pour la
     * sémantique complète.
     */
    fun setReaction(messageId: Long, emoji: String?) {
        if (vaultMessageBlocked()) return
        viewModelScope.launch {
            // Emoji retiré éventuel, lu AVANT l'update : [SetReactionResult.Removed]
            // ne porte pas l'emoji retiré, et c'est lui qu'il faut envoyer au
            // correspondant (`Removed a like from "…"`). Lecture indexée, négligeable.
            val previousEmoji = runCatching { repo.findMessageById(messageId)?.reactionEmoji }
                .getOrNull()
            val result = runCatching { repo.setReaction(messageId, emoji) }
                .onFailure { timber.log.Timber.w(it, "setReaction(%d, %s) failed", messageId, emoji) }
                .getOrNull() ?: return@launch

            // Dispatch SMS sur First (null → emoji), Changed (A → B) et Removed
            // (emoji → null, forme de retrait Apple). Voir KDoc de [setReaction].
            //
            // [SetReactionResult.Changed] does not carry the messageId (the sealed type
            // is shared across the repo layer), so we close over the [messageId] /
            // [emoji] parameters from the enclosing call — both are still in scope and
            // describe the exact state the repo just committed.
            val targetMessageId: Long
            val targetEmoji: String
            val targetIsRemoval: Boolean
            // v1.6.0 (audit Q3) — `when` exhaustif sur sealed : pas de branche `else`
            // pour qu'une future variante du sealed interface fasse échouer la compilation
            // ici plutôt que d'être avalée silencieusement.
            when (result) {
                is SetReactionResult.First -> {
                    targetMessageId = result.messageId
                    targetEmoji = result.emoji
                    targetIsRemoval = false
                }
                is SetReactionResult.Changed -> {
                    targetMessageId = messageId
                    targetEmoji = result.to
                    targetIsRemoval = false
                }
                SetReactionResult.Removed -> {
                    targetMessageId = messageId
                    targetEmoji = previousEmoji ?: return@launch
                    targetIsRemoval = true
                }
                SetReactionResult.Noop -> return@launch
            }

            // Round 12 — record the emoji as recently used for the
            // quick-reaction bar. Only for actual sets (First / Changed):
            // removals pass `null` and Noops return above. A DataStore
            // failure must not break the reaction itself — it is best
            // effort, like the dispatch below.
            if (!emoji.isNullOrBlank()) {
                runCatching { recentReactionsStore.recordUsed(emoji) }
                    .onFailure {
                        timber.log.Timber.w(it, "setReaction recent record failed")
                    }
            }

            // v1.3.1 audit P1 — tout le bloc post-dispatch est wrappé : un crash DataStore
            // (CorruptionException, IOException disque plein) ne doit pas remonter au
            // ViewModelScope (= crash process). Log + return safe.
            runCatching {
                // v1.3.1 audit F1/F2 — defense-in-depth : le UseCase résout les
                // destinataires (expéditeur unique pour un message entrant, toute
                // la conversation pour un de nos propres messages), mais on garde
                // un guard ici pour ne pas envoyer sur un message disparu. Le repo
                // a déjà mis à jour la colonne reaction_emoji ; on ne touche pas
                // au badge local (cohérent avec la sémantique "réaction locale
                // toujours possible").
                val targetMessage = repo.findMessageById(targetMessageId)
                if (targetMessage == null) return@runCatching
                // Anti-race retrait : si une réaction est revenue entre-temps, le
                // retrait n'a plus lieu d'être envoyé.
                if (targetIsRemoval && targetMessage.reactionEmoji != null) return@runCatching

                // Feedback round 5 — envoi immédiat, sans dialog de confirmation :
                // la réaction part dès qu'elle est posée, changée ou retirée. La
                // lecture du snapshot se fait via `cachedSettings` comme les autres
                // sites PERF-01 (plus de write précédent à attendre depuis la
                // suppression du dialog).
                val sending = cachedSettings.value.sending
                if (!sending.sendReactionsToRecipient) return@runCatching
                dispatchReactionSms(
                    targetMessageId,
                    targetEmoji,
                    sending.reactionFormat,
                    isRemoval = targetIsRemoval,
                )
            }.onFailure {
                timber.log.Timber.w(it, "setReaction post-emit failed for %d", targetMessageId)
            }
        }
    }

    /**
     * v1.3.1 — chemin commun d'envoi SMS d'une réaction, appelé directement
     * par [setReaction] (feedback round 5 : plus de dialog de confirmation,
     * l'envoi est immédiat). Propage les erreurs via [Event.SendError]
     * (snack utilisateur), comme tout autre envoi. Les cibles (expéditeur
     * unique du message entrant, toute la conversation pour un de nos propres
     * messages) sont résolues dans [SendReactionUseCase].
     *
     * **Dedup X2 (audit v1.3.1)** : un utilisateur qui hésite peut générer la séquence
     * `null → ❤️ → null → ❤️ → …`, chaque pose étant un `SetReactionResult.First` (donc
     * éligible à l'envoi). Sans garde, c'est 1 SMS facturé par cycle. On stocke en RAM
     * (session, pas DataStore — c'est une protection contre les rafales, pas un cache
     * d'état long terme) la dernière dispatch par messageId et on skip si < 60 secondes.
     *
     * Retourne :
     *   - [DispatchOutcome.DedupSkipped] : dans la fenêtre, rien tenté
     *   - [DispatchOutcome.Sent] : le use case a renvoyé [Outcome.Success]
     *   - [DispatchOutcome.Failed] : tentative effectuée mais échouée (snack émis)
     *
     * @param format v1.8.0 (bug 5 fix) — passé par le caller qui a déjà lu le snapshot
     *   `sending` une fois ; évite une 2e lecture DataStore par envoi de réaction.
     *   Voir [com.relay.sms.domain.model.ReactionFormat] pour les 3 options
     *   (READABLE_FR par défaut, TAPBACK_EN pour compat iPhone, EMOJI_ONLY minimal).
     */
    private suspend fun dispatchReactionSms(
        messageId: Long,
        emoji: String,
        format: com.relay.sms.domain.model.ReactionFormat,
        isRemoval: Boolean = false,
    ): DispatchOutcome {
        val now = System.currentTimeMillis()
        // v1.3.5 G7 audit fix — purge opportuniste des entries expirées AVANT lecture
        // (la map croîtrait sinon linéairement avec le nb de messages réagis pendant
        // la vie du ViewModel). Coût O(N) acceptable car N est borné par la fenêtre
        // de dedup et l'activité utilisateur (typiquement < 50 entries).
        recentlySentReactionFor.entries.removeAll { now - it.value.timestamp > REACTION_DEDUP_WINDOW_MS }
        // v1.4.1 — dedup ne s'applique QU'AU MÊME emoji. Si l'utilisateur change
        // (❤️ → 👍), la réaction part même si on est dans la fenêtre 60s — sinon le
        // destinataire reste bloqué sur la 1ʳᵉ réaction et ne voit jamais le changement.
        // Le retrait est une direction distincte : poser puis retirer dans la fenêtre
        // doit partir aussi, sinon le correspondant garde une réaction retirée.
        // (Conditions découpées en booléens nommés : Detekt ComplexCondition max 3.)
        val last = recentlySentReactionFor[messageId]
        val sameReaction = last != null &&
            last.emoji == emoji && last.isRemoval == isRemoval
        val withinWindow = last != null &&
            now - last.timestamp < REACTION_DEDUP_WINDOW_MS
        if (sameReaction && withinWindow) {
            timber.log.Timber.d(
                "dispatchReactionSms: dedup re-send on %d within %ds",
                messageId,
                REACTION_DEDUP_WINDOW_MS / 1000,
            )
            return DispatchOutcome.DedupSkipped
        }
        recentlySentReactionFor[messageId] =
            ReactionDispatch(emoji = emoji, timestamp = now, isRemoval = isRemoval)
        return when (val res = sendReaction(messageId, emoji, format, isRemoval)) {
            is Outcome.Success -> DispatchOutcome.Sent
            is Outcome.Failure -> {
                _events.tryEmit(Event.SendError(res.error))
                DispatchOutcome.Failed
            }
        }
    }

    /** v1.3.1 — résultat triadique de [dispatchReactionSms] (audit X2 + X3). */
    private enum class DispatchOutcome { Sent, Failed, DedupSkipped }

    /**
     * v1.4.1 — `(emoji, timestamp)` tuple. Track emoji in addition to time so the dedup
     * only fires on **same emoji + within 60s** — a legitimate change of heart
     * (❤️ → 👍) bypasses the window and reaches the correspondent. [isRemoval]
     * distinguishes a pose from a retrait of the same emoji.
     */
    private data class ReactionDispatch(
        val emoji: String,
        val timestamp: Long,
        val isRemoval: Boolean = false,
    )

    /**
     * X2 — dedup en mémoire des envois récents de réactions. Clé = messageId, valeur =
     * dernier `(emoji, epoch ms)` dispatché. RAM seulement (perdu au kill process) —
     * voulu : c'est une protection courte fenêtre contre les rafales de taps sur
     * **le même emoji**, pas un journal pérenne.
     */
    private val recentlySentReactionFor = mutableMapOf<Long, ReactionDispatch>()

    /**
     * Receives an attachment URI from [com.relay.sms.ui.components.AttachmentPickerSheet]
     * (#2) and dispatches it as a multipart MMS via [SendMediaMmsUseCase].
     *
     * v1.2.1 — the URI is read through `ContentResolver`, copied into a private cache file
     * (`cache/media_outgoing/`) so the system content URI is no longer needed past the call,
     * then handed to the use case. The use case caps payload at 300 KB total (Free MMSC is
     * the tightest French carrier).
     *
     * Photo / Video / Contact card / arbitrary file are all routed through the same path; the
     * MIME type is detected from the content resolver, with a fallback per [kind] for cases
     * where the system doesn't expose it.
     */
    fun onAttachmentPicked(
        uri: android.net.Uri,
        kind: com.relay.sms.ui.components.AttachmentKind,
    ) {
        viewModelScope.launch { stageAttachmentPicked(uri, kind) }
    }

    /**
     * Kristin 2026-12-04 — a sticker tap sends immediately, like
     * the chunked/oversized sticker already did; ordinary
     * same-pack stickers staging for the blue send button was
     * the inconsistency. The sticker sends alone: composer text
     * and staged attachments are neither consumed nor sent.
     * Confirm-before-send still gates it (the dialog then sends
     * only this sticker). Notes never call this — their picker
     * host stages into the note.
     */
    fun sendStickerNow(uri: android.net.Uri) {
        if (vaultMessageBlocked()) return
        if (cachedSettings.value.sending.confirmBeforeBroadcast) {
            pendingStickerConfirm = { dispatchStickerNow(uri) }
            _state.update {
                it.copy(pendingAttachmentSend = true, pendingStickerSend = true)
            }
            return
        }
        dispatchStickerNow(uri)
    }

    private fun dispatchStickerNow(uri: android.net.Uri) {
        val conv = _state.value.conversation ?: return
        // Instant bubble in the tap: name resolution, the cache
        // copy, promotion and the encryption gate all ran before
        // the real row landed.
        val optimisticId = addOptimisticSend(
            previewUri = uri.toString(),
            mimeType = "image/png",
            isSticker = true,
        )
        viewModelScope.launch {
            val sourceName = resolveDisplayName(uri)
            val mime = com.relay.sms.data.stickers.stickerMimeTypeForFileName(sourceName)
                ?: context.contentResolver.getType(uri) ?: "image/png"
            val displayName = sourceName
                ?: context.getString(com.relay.sms.R.string.attachment_generic_name)
            updateOptimisticMatchNames(optimisticId, setOf(displayName))
            val file = copyAttachmentToCache(uri, mime, sourceName)
            if (file == null) {
                finishOptimisticSend(optimisticId, success = false)
                _events.tryEmit(
                    Event.ShowSnackbar(
                        snackEchecPieceJointe(
                            com.relay.sms.ui.components.AttachmentKind.PHOTO,
                        ),
                        isError = true,
                    ),
                )
                return@launch
            }
            if (file.length() > carrierPayloadCapBytes()) {
                finishOptimisticSend(optimisticId, success = false)
                runCatching { file.delete() }
                _events.tryEmit(Event.ShowSnackbar(snackStickerTooLarge()))
                return@launch
            }
            val res = withContext(NonCancellable + io) {
                envoyer.invoke(
                    conv.addresses,
                    "",
                    attachments = listOf(
                        SendMediaMmsUseCase.AttachmentPayload(
                            file = file,
                            mimeType = mime,
                            displayName = displayName,
                        ),
                    ),
                    conversationId = conversationId,
                )
            }
            if (res is Outcome.Failure) {
                // Re-stage for retry, like a failed staged send.
                _state.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + PendingAttachment(
                            file = file,
                            mimeType = mime,
                            displayName = displayName,
                            sizeBytes = file.length(),
                        ),
                    )
                }
                _events.tryEmit(Event.SendError(res.error))
            }
            ThreadOpenDiagnostics(context).append(
                "media-send sticker id=$optimisticId dispatch=" +
                    if (res is Outcome.Success) "handed-off" else "failed",
            )
            if (res is Outcome.Success) clearTypingAfterSend()
            finishOptimisticSend(optimisticId, res is Outcome.Success)
        }
    }

    /** Gallery multi-select: stage each pick in order. */
    fun onAttachmentsPicked(uris: List<android.net.Uri>) {
        viewModelScope.launch {
            for (uri in uris) {
                stageAttachmentPicked(
                    uri,
                    com.relay.sms.ui.components.AttachmentKind.PHOTO,
                )
            }
        }
    }

    /**
     * Large-file warning, Proceed: stage the head of the queue
     * (copying it now when the warning preceded the copy), then
     * show the next queued warning, if any.
     */
    fun confirmLargeAttachment() {
        val pending = pendingLargeAttachments.removeFirstOrNull() ?: run {
            _state.update { it.copy(pendingLargeAttachmentSize = null) }
            return
        }
        _state.update {
            it.copy(
                pendingLargeAttachmentSize =
                pendingLargeAttachments.firstOrNull()?.sizeBytes,
            )
        }
        viewModelScope.launch {
            val file = pending.file
            if (file != null && pending.mimeType != null &&
                pending.displayName != null
            ) {
                if (!stageChunkedMediaIfEligible(
                        file,
                        pending.mimeType,
                        pending.displayName,
                    )
                ) {
                    stageWithinCarrierBudget(
                        file,
                        pending.mimeType,
                        pending.displayName,
                    )
                }
            } else if (pending.uri != null) {
                stageAttachmentPicked(pending.uri, pending.kind, true)
            }
        }
    }

    /** Large-file warning, Cancel: drop the head, show the next. */
    fun cancelLargeAttachment() {
        val pending = pendingLargeAttachments.removeFirstOrNull()
        pending?.file?.let { runCatching { it.delete() } }
        _state.update {
            it.copy(
                pendingLargeAttachmentSize =
                pendingLargeAttachments.firstOrNull()?.sizeBytes,
            )
        }
    }

    /** Queues one large pick behind the warning dialog. */
    private fun queueLargeAttachment(pending: PendingLargeAttachment) {
        pendingLargeAttachments.addLast(pending)
        _state.update {
            it.copy(
                pendingLargeAttachmentSize =
                pendingLargeAttachments.firstOrNull()?.sizeBytes,
            )
        }
    }

    /**
     * Kristin 2026-12-08 — over 64 MB warns instead of refusing
     * (see [LargeAttachmentPolicy]): the declared size gates
     * BEFORE any copy, so Cancel costs nothing and Proceed
     * resumes staging. Contacts skip it (a vCard is never large;
     * its URI declares no meaningful size). True = stage now.
     */
    /**
     * Kristin 2026-12-31 — the over-64MB warning is skipped
     * only while this encrypted 1:1 peer's Relay direct
     * channel is established ([UiState.directExtrasConnected]
     * is CONNECTED-only; on a linked tablet it mirrors the
     * hub phone's channel, which is where the media rides).
     * Direct merely enabled or connecting still warns, as
     * does every MMS-path send.
     */
    private fun directEstablishedForLargeFile(): Boolean {
        val state = _state.value
        return state.directExtrasConnected &&
            state.conversation?.isGroup != true &&
            state.e2ePeerState == E2ePeerState.ENCRYPTED
    }

    private suspend fun largeGateAllows(
        uri: android.net.Uri,
        kind: com.relay.sms.ui.components.AttachmentKind,
        source: android.net.Uri,
        largeConfirmed: Boolean,
    ): Boolean {
        if (largeConfirmed ||
            kind == com.relay.sms.ui.components.AttachmentKind.CONTACT
        ) {
            return true
        }
        val declaredSize = tailleDeclareeDe(source)
        return when (
            LargeAttachmentPolicy.decision(
                declaredSize,
                directEstablishedForLargeFile(),
            )
        ) {
            LargeAttachmentPolicy.Decision.Warn -> {
                queueLargeAttachment(
                    PendingLargeAttachment(
                        uri = uri,
                        kind = kind,
                        sizeBytes = declaredSize ?: 0L,
                    ),
                )
                false
            }
            LargeAttachmentPolicy.Decision.RefuseTooLarge -> {
                _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(
                            com.relay.sms.R.string.large_file_too_large,
                        ),
                        isError = true,
                    ),
                )
                false
            }
            LargeAttachmentPolicy.Decision.Proceed -> true
        }
    }

    /**
     * A provider that declared no size: the bounded copy already
     * happened, but the warning still gates staging (and
     * therefore sending) — Proceed stages this very file,
     * Cancel deletes it. True when queued behind the dialog.
     */
    private fun queueLargeCopiedIfNeeded(
        file: java.io.File,
        kind: com.relay.sms.ui.components.AttachmentKind,
        mime: String,
        displayName: String,
        largeConfirmed: Boolean,
    ): Boolean {
        val warn = !largeConfirmed &&
            LargeAttachmentPolicy.decision(
                file.length(),
                directEstablishedForLargeFile(),
            ) == LargeAttachmentPolicy.Decision.Warn
        if (warn) {
            queueLargeAttachment(
                PendingLargeAttachment(
                    uri = null,
                    kind = kind,
                    sizeBytes = file.length(),
                    file = file,
                    mimeType = mime,
                    displayName = displayName,
                ),
            )
        }
        return warn
    }

    private suspend fun stageAttachmentPicked(
        uri: android.net.Uri,
        kind: com.relay.sms.ui.components.AttachmentKind,
        largeConfirmed: Boolean = false,
    ) {
        if (_state.value.conversation != null) {
            val cr = context.contentResolver
            // v1.28.3 (audit global, X-02 — mesure sur le S9) — un CONTACT n'est pas un fichier.
            //
            // Le selecteur rend l'URI d'une fiche, dont `openInputStream` ne lit rien et dont
            // `getType` repond `vnd.android.cursor.item/contact` : la copie echouait a tous les
            // coups, et joindre un contact n'a jamais fonctionne. La carte de visite se lit a
            // une autre adresse — cf. [ContactCardSource]. Une fiche illisible garde le message
            // d'echec, qui devient vrai.
            val carte = if (kind == com.relay.sms.ui.components.AttachmentKind.CONTACT) {
                val resolue = kotlinx.coroutines.withContext(io) { ContactCardSource(cr).resoudre(uri) }
                if (resolue == null) {
                    _events.tryEmit(Event.ShowSnackbar(snackEchecPieceJointe(kind), isError = true))
                    return
                }
                resolue
            } else {
                null
            }
            val source = carte?.uri ?: uri
            // Resolve the user-facing name via OpenableColumns when possible — Android's
            // PickVisualMedia / OpenDocument both expose it. Falls back to the cached filename
            // (auto-generated, so always visually ugly, hence the lookup).
            // v1.28.12 — le nom de repli passe par `strings.xml`. Il était écrit en dur, en
            // français : « Pièce jointe » s'affichait en légende du chip ET comme
            // `contentDescription`, donc lu par TalkBack, quelle que soit la langue de
            // l'application. Le `context` est celui de l'application, et la langue par
            // application s'applique au processus : il rend bien la langue choisie.
            // Round 33 follow-up — the source name BEFORE the generic fallback: a sticker
            // render's FileProvider name starts with `sticker-`, and the copy keeps that
            // marker in the staged filename so the stored row still says "sticker" (see
            // `outgoingCacheFileName`). The fallback string is never a sticker name.
            // Resolved once: the display name and the copy share it.
            val sourceName = carte?.nomDeFichier ?: resolveDisplayName(uri)
            // A .tgs sticker has no resolver MIME type; the photo
            // fallback would mislabel it image/jpeg (see
            // stickerMimeTypeForFileName).
            val mime = carte?.mime
                ?: com.relay.sms.data.stickers.stickerMimeTypeForFileName(sourceName)
                ?: cr.getType(uri) ?: when (kind) {
                com.relay.sms.ui.components.AttachmentKind.PHOTO -> "image/jpeg"
                com.relay.sms.ui.components.AttachmentKind.VIDEO -> "video/mp4"
                else -> "application/octet-stream"
            }
            val displayName = sourceName
                ?: context.getString(com.relay.sms.R.string.attachment_generic_name)
            if (!largeGateAllows(uri, kind, source, largeConfirmed)) return
            val file = copyAttachmentToCache(source, mime, sourceName)
            if (file == null) {
                _events.tryEmit(Event.ShowSnackbar(snackEchecPieceJointe(kind), isError = true))
                return
            }
            val queued = queueLargeCopiedIfNeeded(
                file,
                kind,
                mime,
                displayName,
                largeConfirmed,
            )
            if (!queued &&
                !stageChunkedMediaIfEligible(file, mime, displayName)
            ) {
                stageWithinCarrierBudget(file, mime, displayName)
            }
        }
    }

    /**
     * Chunked HD staging for [stageAttachmentPicked]: true when the
     * attachment was staged as chunked media (the caller is done),
     * false to fall through to the plain carrier-budget path.
     * Extracted so the caller stays under Detekt's complexity and
     * return-count thresholds.
     */
    private suspend fun stageChunkedMediaIfEligible(
        file: java.io.File,
        mime: String,
        displayName: String,
    ): Boolean {
        // Chunked HD: an oversize photo/video to an encrypted
        // Relay peer stages uncompressed and chunks at send
        // (single attachment; caption rides the leader chunk).
        // Plain peers / setting off keep compress-or-refuse. A
        // Klipy GIF arrives here oversize only when its download
        // kept the MEDIUM rendition for this path (encrypted +
        // HD on); it then chunks exactly like an attached GIF,
        // photo cap included — over-cap falls through to the
        // carrier refusal below.
        val chunkExt = displayName.substringAfterLast('.', "").lowercase()
            .ifEmpty {
                when (mime.lowercase()) {
                    "image/jpeg" -> "jpg"
                    "image/png" -> "png"
                    "image/webp" -> "webp"
                    "image/gif" -> "gif"
                    "video/mp4" -> "mp4"
                    "video/quicktime" -> "mov"
                    "video/webm" -> "webm"
                    else -> ""
                }
            }
        val chunkCapBytes = com.relay.sms.data.stickers.mediaChunkCapBytes(chunkExt)
        val chunkableMedia = (mime.startsWith("image/") || mime.startsWith("video/")) &&
            !displayName.startsWith(
                com.relay.sms.core.mms.MmsConstants.STICKER_FILENAME_PREFIX,
                ignoreCase = true,
            ) &&
            file.length() > carrierPayloadCapBytes() &&
            _state.value.pendingAttachments.all { it.chunkedMedia } &&
            cachedSettings.value.sending.effectiveChunkedHdSending &&
            isThreadEncryptedNow() &&
            chunkCapBytes != null
        if (chunkableMedia && chunkCapBytes != null) {
            // Send caps stay ~7 MB photo/GIF and ~14 MB video.
            // A still photo compresses toward the HD target
            // (~500 KB at 1920 px, Kristin's reference stats),
            // NOT the 280 KiB single-MMS carrier ceiling: an
            // E2E HD photo over the ceiling chunks into two
            // MMS, which is acceptable — the SMS spend Kristin
            // cares about is the one media-key segment, the
            // same whether the photo is one MMS or two chunks
            // (2026-12-24; HD can be disabled in Sending
            // settings). Plain (non-E2E) photos never reach
            // here and still shrink to the carrier budget.
            // A video transcodes at send only over its cap; a
            // GIF can't recompress without losing animation.
            val overCap = file.length() > chunkCapBytes
            val isGif = mime.equals("image/gif", ignoreCase = true)
            val photoTarget = com.relay.sms.data.stickers.HD_PHOTO_TARGET_BYTES
            if (mime.startsWith("image/") && !isGif && file.length() > photoTarget) {
                val reduced = compressHdPhoto(file, photoTarget)
                if (reduced != null) {
                    val (reducedFile, reducedMime) = reduced
                    val reducedExt = if (reducedMime == "image/webp") "webp" else "jpg"
                    _state.update {
                        it.copy(
                            pendingAttachments = it.pendingAttachments + PendingAttachment(
                                file = reducedFile,
                                mimeType = reducedMime,
                                displayName = displayName
                                    .substringBeforeLast('.') + "." + reducedExt,
                                sizeBytes = reducedFile.length(),
                                chunkedMedia = true,
                            ),
                        )
                    }
                    return true
                }
                if (overCap) {
                    // Recompression failed over the cap: fall
                    // through to plain compress-or-refuse below.
                    return false
                }
                // Under the cap, a failed target compression
                // still stages the original below.
            }
            if (!overCap || mime.startsWith("video/")) {
                if (overCap) {
                    _events.tryEmit(
                        Event.ShowSnackbar(
                            context.getString(
                                com.relay.sms.R.string.media_lower_quality_note,
                            ),
                        ),
                    )
                }
                val estimated = if (mime.startsWith("video/")) {
                    withContext(io) {
                        com.relay.sms.media.VideoTranscoder
                            .plannedTargetBytes(file, chunkCapBytes)
                    }?.takeIf { it < file.length() }
                } else {
                    null
                }
                _state.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + PendingAttachment(
                            file = file,
                            mimeType = mime,
                            displayName = displayName,
                            sizeBytes = file.length(),
                            chunkedMedia = true,
                            estimatedSendBytes = estimated,
                        ),
                    )
                }
                return true
            }
        }
        return false
    }

    /**
     * The plain carrier-budget staging tail of [stageAttachmentPicked]
     * (shared image budget, recompression, projected-total refusal).
     * Extracted so the caller stays under Detekt's complexity and
     * return-count thresholds.
     */
    private suspend fun stageWithinCarrierBudget(
        file: java.io.File,
        mime: String,
        displayName: String,
    ) {
        // v1.28.3 (audit global, X-03 — mesure sur le S9) — le plafond se PARTAGE entre
        // les images.
        //
        // Chaque image etait compressee pour tenir SEULE sous les 280 Ko, puis l'ajout de la
        // seconde faisait depasser le total : « Limite MMS atteinte » des la deuxieme photo,
        // quelle qu'elle soit. Envoyer deux photos etait impossible. Le plafond est desormais
        // divise entre les images du message, texte et pieces non compressibles deduits
        // d'abord ; celles deja en attente sont recompressees a leur nouvelle part, et le
        // refus ne vient que lorsque la part de chacune tomberait sous le seuil de
        // lisibilite — cf. [MmsAttachmentBudget].
        //
        // v1.3.4 — la PJ est AJOUTEE a la liste `pendingAttachments` ; l'utilisateur
        // visualise tout dans la bande du composeur et touche Envoyer quand il a fini.
        // Plain MMS (Kristin 2026-12-23): a GIF or video over the
        // carrier budget shrinks instead of refusing — GIF frames
        // scale/thin with animation preserved, video transcodes,
        // stills recompress. Compressible media (image + video,
        // never stickers) share the budget after caption bytes
        // (UTF-8, not chars) and non-compressible parts.
        val estSticker = displayName.startsWith(
            com.relay.sms.core.mms.MmsConstants.STICKER_FILENAME_PREFIX,
            ignoreCase = true,
        )
        val compressible = !estSticker &&
            (mime.startsWith("image/") || mime.startsWith("video/"))
        val enAttente = _state.value.pendingAttachments
        val draftLen = _state.value.draft.toByteArray(Charsets.UTF_8).size.toLong()
        fun pendingCompressible(pj: PendingAttachment): Boolean =
            !pj.displayName.startsWith(
                com.relay.sms.core.mms.MmsConstants.STICKER_FILENAME_PREFIX,
                ignoreCase = true,
            ) && (pj.mimeType.startsWith("image/") || pj.mimeType.startsWith("video/"))
        val autres = enAttente.filterNot { pendingCompressible(it) }.sumOf { it.sizeBytes } +
            (if (compressible) 0L else file.length())
        val nombreMedia = enAttente.count { pendingCompressible(it) } +
            (if (compressible) 1 else 0)
        val payloadCapBytes = carrierPayloadCapBytes()
        val part = if (nombreMedia == 0) {
            payloadCapBytes
        } else {
            MmsAttachmentBudget.partParImage(payloadCapBytes, draftLen, autres, nombreMedia)
        }
        if (part == null) {
            runCatching { file.delete() }
            _events.tryEmit(Event.ShowSnackbar(snackAttachCapReached()))
            return
        }
        val (finalFile, finalMime, finalName) = if (compressible && file.length() > part) {
            shrinkPlainAttachment(file, mime, displayName, part)
        } else {
            Triple(file, mime, displayName)
        }
        // Already-staged media take their new share too.
        val reequilibrees = enAttente.map { pj ->
            if (pendingCompressible(pj) && pj.sizeBytes > part) {
                val (reduite, reduiteMime, reduiteName) =
                    shrinkPlainAttachment(pj.file, pj.mimeType, pj.displayName, part)
                pj.copy(
                    file = reduite,
                    mimeType = reduiteMime,
                    displayName = reduiteName,
                    sizeBytes = reduite.length(),
                )
            } else {
                pj
            }
        }
        val projected = reequilibrees.sumOf { it.sizeBytes } + finalFile.length() + draftLen
        if (projected > payloadCapBytes) {
            runCatching { finalFile.delete() }
            _state.update { it.copy(pendingAttachments = reequilibrees) }
            val message = if (estSticker) snackStickerTooLarge() else snackAttachCapReached()
            _events.tryEmit(Event.ShowSnackbar(message))
            return
        }
        _state.update {
            it.copy(
                pendingAttachments = reequilibrees + PendingAttachment(
                    file = finalFile,
                    mimeType = finalMime,
                    displayName = finalName,
                    sizeBytes = finalFile.length(),
                ),
            )
        }
    }

    /**
     * Shrink one plain-MMS attachment toward [budget] instead of
     * refusing it: GIFs scale/thin frames (animation, delays and
     * loop preserved), videos transcode to MP4, APNGs convert to
     * animated WebP when that fits, stills recompress (alpha kept
     * as WebP, never flattened to JPEG). Animated WebP frames
     * cannot be decoded frame-by-frame with platform APIs, so an
     * over-budget animated WebP returns untouched and the caller
     * refuses honestly rather than flattening it. Failure at any
     * step returns the original triple.
     */
    private suspend fun shrinkPlainAttachment(
        file: java.io.File,
        mime: String,
        displayName: String,
        budget: Long,
    ): Triple<java.io.File, String, String> {
        if (file.length() <= budget) return Triple(file, mime, displayName)
        val stem = displayName.substringBeforeLast('.', displayName)
        return when {
            mime.equals("image/gif", ignoreCase = true) ->
                kotlinx.coroutines.withContext(io) {
                    val shrunk = runCatching {
                        com.relay.sms.data.media.GifDownscale.shrinkToBudget(
                            file.readBytes(),
                            budget,
                        )
                    }.getOrNull()
                    if (shrunk == null) {
                        Triple(file, mime, displayName)
                    } else {
                        val out = java.io.File(
                            file.parentFile,
                            file.nameWithoutExtension + "-shrunk.gif",
                        )
                        out.writeBytes(shrunk)
                        runCatching { file.delete() }
                        Triple(out, "image/gif", "$stem.gif")
                    }
                }
            mime.startsWith("video/") ->
                kotlinx.coroutines.withContext(io) {
                    var done: java.io.File? = null
                    for (target in longArrayOf(budget, budget * 7 / 10)) {
                        val out = java.io.File(
                            file.parentFile,
                            file.nameWithoutExtension + "-shrunk.mp4",
                        )
                        done = com.relay.sms.media.VideoTranscoder.transcode(
                            file,
                            out,
                            target,
                        )
                        if (done != null) break
                    }
                    if (done == null) {
                        Triple(file, mime, displayName)
                    } else {
                        runCatching { file.delete() }
                        Triple(done, "video/mp4", "$stem.mp4")
                    }
                }
            mime.startsWith("image/") -> shrinkPlainStill(file, mime, displayName, budget)
            else -> Triple(file, mime, displayName)
        }
    }

    /** Still/animated image arm of [shrinkPlainAttachment]. */
    private suspend fun shrinkPlainStill(
        file: java.io.File,
        mime: String,
        displayName: String,
        budget: Long,
    ): Triple<java.io.File, String, String> {
        val stem = displayName.substringBeforeLast('.', displayName)
        val bytes = kotlinx.coroutines.withContext(io) {
            runCatching { file.readBytes() }.getOrNull()
        }
        val animated = bytes != null &&
            com.relay.sms.data.stickers.isAnimatedSticker(bytes)
        var result = Triple(file, mime, displayName)
        if (animated && bytes != null) {
            // APNG -> animated WebP when it fits; animated WebP has
            // no frame-decode path, so it stays untouched (refused
            // by the projection, never flattened to a still).
            val normalizedBytes = kotlinx.coroutines.withContext(io) {
                com.relay.sms.data.stickers.ApngStickerNormalizer.normalize(bytes)?.bytes
            }
            if (normalizedBytes != null && normalizedBytes.size.toLong() <= budget) {
                val out = java.io.File(
                    file.parentFile,
                    file.nameWithoutExtension + "-shrunk.webp",
                )
                kotlinx.coroutines.withContext(io) { out.writeBytes(normalizedBytes) }
                runCatching { file.delete() }
                result = Triple(out, "image/webp", "$stem.webp")
            }
        } else {
            val transparent = kotlinx.coroutines.withContext(io) {
                val decoded = decoderReduite(file, 800)
                val alpha = decoded?.let { hasTransparentPixel(it) } ?: false
                decoded?.recycle()
                alpha
            }
            val compressed = if (transparent) null else compressImage(file, budget)
            result = when {
                compressed != null -> Triple(compressed, "image/jpeg", "$stem.jpg")
                else -> compressHdPhoto(file, budget)?.let { reduced ->
                    val ext = if (reduced.second == "image/webp") "webp" else "jpg"
                    Triple(reduced.first, reduced.second, "$stem.$ext")
                } ?: result
            }
        }
        return result
    }

    /**
     * v1.3.4 — envoie en UN SEUL MMS multipart le texte du draft + toutes les PJ
     * actuellement stagées. Vide le draft et la liste pendingAttachments en cas de
     * succès. En cas d'échec : on garde les PJ stagées pour permettre un retry sans
     * re-pick (les fichiers ne sont PAS supprimés).
     *
     * Si `pendingAttachments` est vide ET draft non vide : route vers le SMS texte
     * standard (pas via cette méthode — `doSend` est l'autre chemin pour texte pur).
     */
    private suspend fun dispatchPendingAttachments() {
        // v1.3.4 M2 — snapshot des PJ au moment du send. Si l'user ajoute une N+1ᵉ PJ
        // pendant que le dispatch est in-flight (1-5 s), elle ne sera PAS wipée par
        // le clear post-Success — on filtre uniquement les PJ effectivement envoyées.
        val pending = _state.value.pendingAttachments
        val conv = _state.value.conversation
        if (pending.isEmpty() || conv == null) return
        val textBody = _state.value.draft
        // v1.28.3 (F22) — cf. [effacerBrouillonSiIntact]. La fenêtre est ici la plus large du
        // fichier : le commentaire M2 juste au-dessus la chiffre lui-même à 1-5 s.
        val revisionEnvoyee = draftRevision

        // v1.3.4 M3 audit fix — re-check cap au moment du send (le check à
        // `onAttachmentPicked` ne couvre PAS le cas où l'user ajoute du texte APRÈS
        // les PJ et fait dépasser le total).
        // Chunked HD media: each attachment is its own transfer,
        // sent one after another (caption on the first leader), so
        // in the thread each shows its own sending card/bar and a
        // failure stays visible per image instead of hiding in a
        // stack. Finished ones group like normal photos.
        if (pending.all { it.chunkedMedia }) {
            // The staged bar clears the moment send is hit
            // (Kristin 2026-12-03: the thumbnail + X lingered
            // for the whole chunked send). The sending card in
            // the thread is the progress surface now; a failed
            // transfer re-stages its attachment for retry.
            _state.update {
                it.copy(
                    pendingAttachments = it.pendingAttachments - pending.toSet(),
                )
            }
            // Instant bubbles for every item, in the tap: the
            // first chunk row only lands after transcode / read /
            // split / preview / retention, and later items wait
            // for the ones before them. Each tile retires when
            // its transfer's first chunk row lands (the transfer
            // id is minted here so the tile can match it).
            val prepared = pending.mapIndexed { index, chunked ->
                val transferId =
                    java.util.UUID.randomUUID().toString().replace("-", "")
                val optimisticId = addOptimisticSend(
                    previewFile = chunked.file,
                    mimeType = chunked.mimeType,
                    caption = if (index == 0) textBody else "",
                    matchNames = setOf(transferId),
                    matchByToken = true,
                )
                Triple(chunked, transferId, optimisticId)
            }
            for ((index, item) in prepared.withIndex()) {
                dispatchChunkedMedia(
                    item.first,
                    if (index == 0) textBody else "",
                    revisionEnvoyee,
                    restageOnFailure = true,
                    transferId = item.second,
                    optimisticSendId = item.third,
                )
            }
            return
        }
        // Caption typed after staging can push the total over:
        // re-shrink compressible media to the new share instead
        // of refusing at send.
        var pendingNow = pending
        val captionBytes = textBody.toByteArray(Charsets.UTF_8).size.toLong()
        if (pendingNow.sumOf { it.sizeBytes } + captionBytes > carrierPayloadCapBytes()) {
            val cap = carrierPayloadCapBytes()
            fun compressible(pj: PendingAttachment): Boolean =
                !pj.displayName.startsWith(
                    com.relay.sms.core.mms.MmsConstants.STICKER_FILENAME_PREFIX,
                    ignoreCase = true,
                ) && (pj.mimeType.startsWith("image/") || pj.mimeType.startsWith("video/"))
            val autres = pendingNow.filterNot { compressible(it) }.sumOf { it.sizeBytes }
            val count = pendingNow.count { compressible(it) }
            val part = if (count == 0) {
                null
            } else {
                MmsAttachmentBudget.partParImage(cap, captionBytes, autres, count)
            }
            if (part != null) {
                pendingNow = pendingNow.map { pj ->
                    if (compressible(pj) && pj.sizeBytes > part) {
                        val (reduite, reduiteMime, reduiteName) =
                            shrinkPlainAttachment(pj.file, pj.mimeType, pj.displayName, part)
                        pj.copy(
                            file = reduite,
                            mimeType = reduiteMime,
                            displayName = reduiteName,
                            sizeBytes = reduite.length(),
                        )
                    } else {
                        pj
                    }
                }
                _state.update { it.copy(pendingAttachments = pendingNow) }
            }
        }
        val totalBytes = pendingNow.sumOf { it.sizeBytes } + captionBytes
        if (totalBytes > carrierPayloadCapBytes()) {
            _events.tryEmit(Event.ShowSnackbar(snackAttachCapReached()))
            return
        }

        // Round 62 — delayed sending: the MMS waits out its delay
        // window like a text send ([sendDelayed]) — same scheduled
        // path, same banner. Placed after the payload-cap check so a
        // delayed MMS keeps the same size guard as an immediate one.
        if (cachedSettings.value.sending.sendDelaySeconds > 0) {
            sendDelayed(textBody)
            return
        }

        val payloads = pendingNow.map { p ->
            // Item 9 — the picked file's display name rides along,
            // so the durable copy keeps the original filename.
            SendMediaMmsUseCase.AttachmentPayload(
                file = p.file,
                mimeType = p.mimeType,
                displayName = p.displayName,
            )
        }
        // Item 7 — a photo reply carries the same armed target as a
        // text reply (the router puts the visible block on the MMS
        // text part). Captured before dispatch, like [doSend].
        val replyTarget = _state.value.replyingTo
        val replyQuote = replyTarget?.let { ReplyQuote(senderAddress = it.address, text = it.body) }
        // v1.26.1 (audit H7 + H8) — même traitement que [doSend] : garde en vol contre le
        // double appui, et envoi non annulable pour qu'un retour arrière ne laisse pas un MMS
        // à moitié parti. On [io] like [doSend]: media encryption
        // and the fragment writes must not block Main either.
        // Staged bar clears at send, like the chunked path; a
        // failure re-stages for retry below.
        _state.update {
            it.copy(
                isSending = true,
                pendingAttachments = it.pendingAttachments - pendingNow.toSet(),
            )
        }
        // Instant bubble in the tap: the real row lands only
        // after promotion + encryption + key messages (hub) or
        // preparation + copy (linked tablet).
        val optimisticId = addOptimisticSend(
            previewFile = pendingNow.first().file,
            mimeType = pendingNow.first().mimeType,
            caption = textBody,
            attachmentCount = pendingNow.size,
            matchNames = pendingNow.map { it.displayName }.toSet(),
        )
        val res = try {
            withContext(NonCancellable + io) {
                // Client mode C3/C5 — the local conversation id lets
                // the wire branch resolve the hub conversation
                // directly (a budget refusal there returns before any
                // optimistic row exists — the staged attachments stay
                // put for retry).
                envoyer.invoke(
                    conv.addresses,
                    textBody,
                    attachments = payloads,
                    replyToMessageId = replyTarget?.id,
                    replyQuote = replyQuote,
                    conversationId = conversationId,
                )
            }
        } finally {
            _state.update { it.copy(isSending = false) }
        }
        when (res) {
            is Outcome.Success -> {
                // M2 audit fix — filter, not wipe, pour préserver les PJ ajoutées
                // pendant le dispatch async.
                val dispatchedSet = pendingNow.toSet()
                _state.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments.filterNot { p -> p in dispatchedSet },
                        // Item 7 — the reply target belongs to the
                        // message that just went out, like [doSend].
                        replyingTo = null,
                    )
                }
                // v1.28.3 (F22) — le texte reçoit enfin le même traitement que les pièces
                // jointes ci-dessus, qui l'avaient depuis la v1.3.4.
                effacerBrouillonSiIntact(revisionEnvoyee)
                clearTypingAfterSend()
                // v1.28.3 (F21) — l'envoi partiel se dit ici AUSSI. Le succes annonce et le
                // brouillon efface pendant qu'un destinataire n'a rien recu, c'est le meme
                // silence que sur la voie SMS ; le corriger d'un seul cote serait reproduire le
                // motif que cette relecture entiere combat.
                // No "Attachment sent" snackbar (Kristin
                // 2026-12-03): the bubble in the thread is the
                // confirmation. Partial sends still speak up.
                if (!res.value.isComplete) {
                    _events.tryEmit(
                        Event.PartialSend(
                            sent = res.value.dispatched.size,
                            failed = res.value.failed.size,
                            blocked = res.value.blocked.size,
                        ),
                    )
                }
            }
            is Outcome.Failure -> {
                // Re-stage les PJ pour retry, ne supprime pas les fichiers cache.
                _state.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments +
                            pendingNow.filterNot { p -> p in it.pendingAttachments },
                    )
                }
                _events.tryEmit(Event.SendError(res.error))
            }
        }
        finishOptimisticSend(optimisticId, res is Outcome.Success)
    }

    /**
     * v1.3.4 — retire UNE PJ de la bande staging (clic sur le X du chip) + supprime
     * son fichier cache. M4 audit fix : matching par **path absolu du fichier**
     * (id stable) au lieu d'index numérique → résistant aux races add/remove qui
     * pourraient sinon viser la mauvaise PJ après un shift d'index.
     */
    fun removePendingAttachment(fileAbsolutePath: String) {
        val current = _state.value.pendingAttachments
        val removed = current.firstOrNull { it.file.absolutePath == fileAbsolutePath } ?: return
        _state.update { it.copy(pendingAttachments = current - removed) }
        runCatching { removed.file.delete() }
    }

    // v1.28.12 (audit B2) — `clearAllPendingAttachments()` a été SUPPRIMÉE. Son KDoc la disait
    // « appelée sur quitter de la conversation » : c'est faux, [onCleared] supprime les fichiers
    // lui-même, et le bouton « Tout supprimer » n'a jamais été exposé. Deux façons de vider la
    // même bande, dont une seule branchée, sur un chemin qui EFFACE des fichiers.

    /**
     * v1.28.3 (F27) — facteur de sous-echantillonnage a appliquer au decodage.
     *
     * Puissance de deux, seule valeur que `BitmapFactory` honore reellement. On s'arrete des que
     * la dimension decodee passe sous [maxDim] : le redimensionnement fin qui suit fait le reste,
     * mais sur un bitmap deja petit. `1` quand les bornes sont inconnues (`outWidth <= 0`), ce
     * qui reproduit le comportement d'avant plutot que de deviner.
     */
    @androidx.annotation.VisibleForTesting
    internal fun echantillonnagePour(largeur: Int, hauteur: Int, maxDim: Int): Int {
        if (largeur <= 0 || hauteur <= 0 || maxDim <= 0) return 1
        var echantillon = 1
        while (maxOf(largeur, hauteur) / (echantillon * 2) >= maxDim) {
            echantillon *= 2
        }
        return echantillon
    }

    /** Resolves OpenableColumns.DISPLAY_NAME for a content URI. */
    private suspend fun resolveDisplayName(uri: android.net.Uri): String? =
        kotlinx.coroutines.withContext(io) {
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
        }

    /**
     * Compress one large still photo toward [budget] on the HD
     * ladder (1920 px long edge first). Opaque photos encode as
     * JPEG; a photo with real transparency encodes as WebP so
     * its alpha survives. Returns file + MIME, or null when no
     * ladder step fits (the caller then stages the original if
     * it is under the send cap).
     */
    private suspend fun compressHdPhoto(
        src: java.io.File,
        budget: Long,
    ): Pair<java.io.File, String>? =
        kotlinx.coroutines.withContext(io) {
            for (maxDim in com.relay.sms.data.stickers.HD_PHOTO_LADDER_DIMS) {
                val scaled = decoderReduite(src, maxDim) ?: continue
                try {
                    val transparent = hasTransparentPixel(scaled)
                    val format = when {
                        !transparent -> android.graphics.Bitmap.CompressFormat.JPEG
                        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R ->
                            android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                        else -> {
                            @Suppress("DEPRECATION")
                            android.graphics.Bitmap.CompressFormat.WEBP
                        }
                    }
                    val ext = if (transparent) "webp" else "jpg"
                    val mime = if (transparent) "image/webp" else "image/jpeg"
                    val out = java.io.File(
                        src.parentFile,
                        src.nameWithoutExtension + "-compressed." + ext,
                    )
                    for (quality in com.relay.sms.data.stickers.HD_PHOTO_LADDER_QUALITIES) {
                        val encoded = runCatching {
                            out.outputStream().use { os ->
                                scaled.compress(format, quality, os)
                            }
                        }.getOrDefault(false)
                        if (encoded && out.length() in 1..budget) {
                            runCatching { src.delete() }
                            return@withContext out to mime
                        }
                    }
                    runCatching { out.delete() }
                } finally {
                    scaled.recycle()
                }
            }
            null
        }

    /** True only when some pixel is actually translucent. */
    private fun hasTransparentPixel(bitmap: android.graphics.Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { android.graphics.Color.alpha(it) < 255 }) return true
        }
        return false
    }

    /**
     * Ré-encode l'image en JPEG jusqu'à tenir sous [budget] : quatre qualités décroissantes à
     * 1600 px, puis à 1024 px, puis à 800 px. Rend le fichier ré-encodé (même dossier) ou `null`
     * si rien n'y fait ; la source n'est supprimée que sur succès.
     *
     * v1.28.3 (audit global, X-03) — le budget est un PARAMÈTRE : la part de cette image dans le
     * plafond du message, et non plus le plafond entier. Les deux paliers de réduction
     * supplémentaires existent pour les petites parts — trois photos se partagent 280 Ko.
     */
    private suspend fun compressImage(
        src: java.io.File,
        budget: Long,
        maxDims: IntArray = intArrayOf(1600, 1024, 800),
        qualities: IntArray = intArrayOf(75, 60, 45, 30),
    ): java.io.File? =
        kotlinx.coroutines.withContext(io) {
            val out = java.io.File(src.parentFile, src.nameWithoutExtension + "-compressed.jpg")
            for (maxDim in maxDims) {
                val scaled = decoderReduite(src, maxDim) ?: continue
                try {
                    for (quality in qualities) {
                        try {
                            out.outputStream().use { os ->
                                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, os)
                            }
                            if (out.length() in 1..budget) {
                                // Drop the source — we only keep the compressed copy from here on.
                                runCatching { src.delete() }
                                return@withContext out
                            }
                        } catch (t: Throwable) {
                            timber.log.Timber.w(t, "JPEG compress dim=%d quality=%d failed", maxDim, quality)
                        }
                    }
                } finally {
                    scaled.recycle()
                }
            }
            runCatching { out.delete() }
            // Last-resort: hand the original back, the use-case will fail the size check and
            // the user sees an explicit "trop volumineux" snackbar instead of a silent black hole.
            null
        }

    /**
     * Décode [src] réduite à [maxDim] au plus.
     *
     * v1.28.3 (F27) — en DEUX PASSES : `decodeFile` en `ARGB_8888` alloue largeur × hauteur × 4
     * octets AVANT tout redimensionnement — ~48 Mo pour 12 Mpx, sur le tas d'une application qui
     * en a rarement autant. La première passe ne lit que l'en-tête, la seconde décode près de la
     * taille voulue.
     *
     * v1.28.3 (audit du 2026-09-09) — CHAQUE allocation est sous `runCatching`, qui attrape
     * `Throwable` donc aussi `OutOfMemoryError`. `createScaledBitmap` ne l'était pas, alors
     * qu'elle alloue un second bitmap pendant que le premier occupe déjà la mémoire — au pire
     * moment ; elle remontait jusqu'à `viewModelScope.launch`, sans gestionnaire : plantage
     * précisément quand la mémoire est sous tension.
     */
    private fun decoderReduite(src: java.io.File, maxDim: Int): android.graphics.Bitmap? {
        val bornes = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { android.graphics.BitmapFactory.decodeFile(src.absolutePath, bornes) }
        val opts = android.graphics.BitmapFactory.Options()
        opts.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        opts.inSampleSize = echantillonnagePour(bornes.outWidth, bornes.outHeight, maxDim)
        val decoded = runCatching { android.graphics.BitmapFactory.decodeFile(src.absolutePath, opts) }
            .getOrNull() ?: return null
        val bitmap = applyExifOrientation(src, decoded)
        if (bitmap.width <= maxDim && bitmap.height <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / maxOf(bitmap.width, bitmap.height)
        return runCatching {
            android.graphics.Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        }.getOrElse {
            bitmap.recycle()
            return null
        }.also { if (it !== bitmap) bitmap.recycle() }
    }

    /**
     * Bake EXIF orientation into [bitmap] before re-encoding —
     * the JPEG/WebP written afterwards carries no EXIF, so an
     * unrotated decode would send sideways. Non-JPEG sources
     * simply report no orientation.
     */
    private fun applyExifOrientation(
        src: java.io.File,
        bitmap: android.graphics.Bitmap,
    ): android.graphics.Bitmap {
        val orientation = runCatching {
            android.media.ExifInterface(src.absolutePath)
                .getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL,
                )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
        val matrix = android.graphics.Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }
        return runCatching {
            android.graphics.Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                matrix,
                true,
            )
        }.getOrDefault(bitmap).also { if (it !== bitmap) bitmap.recycle() }
    }

    /**
     * Copies the content-URI handed back by the system picker into our private cache so the
     * MMS dispatch path can read it as a regular file (the system URI can revoke its grant
     * the moment the picker activity finishes). Returns `null` on IO error or empty content.
     */
    private suspend fun copyAttachmentToCache(
        uri: android.net.Uri,
        mime: String,
        sourceName: String?,
    ): java.io.File? =
        kotlinx.coroutines.withContext(io) {
            val ext = mime.substringAfter('/', "bin").take(8).replace(Regex("[^A-Za-z0-9]"), "")
            val dir = java.io.File(context.cacheDir, "media_outgoing").apply { mkdirs() }
            val target = java.io.File(dir, outgoingCacheFileName(sourceName, ext))
            // v1.28.3 (F27) — la copie est BORNEE, et le refus precede l'ecriture quand il peut.
            //
            // `input.copyTo(it)` recopiait l'integralite de ce que le selecteur rendait, sans
            // aucune limite, AVANT tout controle de taille — celui-ci n'arrive qu'apres la
            // compression, plusieurs dizaines de lignes plus loin. Choisir une video de deux
            // gigaoctets remplissait donc le cache de l'application, et potentiellement
            // l'appareil, pour un fichier qu'on allait refuser de toute facon.
            //
            // Deux gardes plutot qu'un : la taille DECLAREE par le fournisseur evite la copie
            // dans le cas courant, et la borne au fil de l'eau rattrape les fournisseurs qui ne
            // la declarent pas — ou qui mentent.
            val tailleDeclaree = tailleDeclareeDe(uri)
            if (tailleDeclaree != null &&
                tailleDeclaree > LargeAttachmentPolicy.CEILING_BYTES
            ) {
                return@withContext null
            }
            // v1.28.4 (F27) — la borne vit dans `LectureBornee`, testée à l'octet ; ici on ne
            // fait que l'appliquer.
            runCatching {
                val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
                val tenue = com.relay.sms.core.io.LectureBornee.recopier(
                    input,
                    target,
                    LargeAttachmentPolicy.CEILING_BYTES,
                    COPIE_TAMPON_BYTES,
                )
                if (tenue) target else null
            }.getOrNull()
        }

    /** v1.28.3 (F27) — taille annoncee par le fournisseur, ou `null` s'il ne la donne pas. */
    private suspend fun tailleDeclareeDe(uri: android.net.Uri): Long? =
        kotlinx.coroutines.withContext(io) {
            runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                    }
            }.getOrNull()
        }

    /**
     * v1.27.2 (audit de cohérence 2026-08-04) — mêmes deux gardes que [doSend] et
     * [dispatchPendingAttachments], qui les portent depuis les audits H7 et H8. Ce troisième
     * chemin d'envoi avait été nommé par l'audit du 2026-08-03 puis oublié du lot de correctifs.
     *
     * - `isSending` : un renvoi part d'un simple appui sur une bulle en échec, et rien à l'écran
     *   ne change pendant la lecture Room. Deux appuis rapprochés lançaient donc deux renvois
     *   concurrents — deux SMS réels, facturés, pour un seul message.
     * - `NonCancellable` : sans lui, un retour arrière pendant le renvoi annulait
     *   `viewModelScope` au milieu de la séquence (insertion système, miroir Room, appel
     *   `SmsManager`) et laissait le message ni envoyé ni marqué en échec.
     *
     * Le garde s'appuie sur le MÊME drapeau `isSending` que les deux jumeaux : un renvoi et un
     * envoi ne peuvent donc pas non plus se chevaucher entre eux.
     */
    fun retry(messageId: Long) {
        if (_state.value.isSending) return
        viewModelScope.launch {
            _state.update { it.copy(isSending = true) }
            try {
                // v1.28.3 (F21) — l'issue de la relance remonte enfin a l'ecran. Elle etait
                // avalee : toucher la bulle rouge d'un destinataire bloque ne produisait
                // strictement RIEN, ni envoi ni message, et l'utilisateur recommencait.
                //
                // Client mode C3 — a failed wire send retries with the
                // SAME client key (the hub dedups on it); the telephony
                // retry path must never run on a linked device. The
                // manager comes from the entry point: this ViewModel
                // is at its constructor-param cap. On [io] like
                // [doSend]: a retry re-encrypts / re-fragments.
                val res = withContext(NonCancellable + io) {
                    if (_state.value.isClientMode) {
                        runCatching { clientSendManager().resend(messageId) }
                            .getOrElse { Outcome.Failure(AppError.Unknown(it)) }
                    } else {
                        retrySend.invoke(messageId)
                    }
                }
                if (res is Outcome.Failure) _events.tryEmit(Event.SendError(res.error))
            } finally {
                _state.update { it.copy(isSending = false) }
            }
        }
    }

    /** Client mode C3 — the send manager, via the entry point (see [retry]). */
    private fun clientSendManager(): com.relay.sms.sync.client.ClientSendManager =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            ClientSendManagerEntryPoint::class.java,
        ).clientSendManager()

    /**
     * Round 71 item 21 — the scheduled-message store, via the
     * entry point (see [clientSendManager]). Null when Hilt
     * cannot serve it (JVM unit tests with a mocked context) —
     * the thread simply shows no inline schedules there.
     */
    private fun scheduledRepositoryOrNull(): ScheduledMessageRepository? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ScheduledRepositoryEntryPoint::class.java,
            ).scheduledMessageRepository()
        }.getOrNull()

    /**
     * Round 71 item 3 — the client write-back sender, via the
     * entry point (see [clientSendManager]); null when Hilt
     * cannot serve it (JVM unit tests with a mocked context).
     */
    private fun clientActionSenderOrNull(): com.relay.sms.sync.client.ClientActionSender? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ClientActionSenderEntryPoint::class.java,
            ).clientActionSender()
        }.getOrNull()

    /**
     * Client mode C5 — asks the downloader for an attachment's bytes
     * (tap-to-download, or the bubble's auto-request on render). A
     * no-op in hub mode: the screen only wires the callback in client
     * mode, and the downloader itself no-ops for a row with no hub id.
     */
    fun requestAttachmentDownload(localAttachmentId: Long) {
        viewModelScope.launch {
            runCatching { clientAttachmentDownloader().request(localAttachmentId) }
        }
    }

    /** Client mode C5 — retries a failed download (tap-to-retry on the failed tile). */
    fun retryAttachmentDownload(localAttachmentId: Long) {
        viewModelScope.launch {
            runCatching { clientAttachmentDownloader().retry(localAttachmentId) }
        }
    }

    /** Client mode C5 — the attachment downloader, via the entry point (see [retry]). */
    private fun clientAttachmentDownloader(): com.relay.sms.sync.client.ClientAttachmentDownloader =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            com.relay.sms.sync.client.ClientAttachmentDownloaderEntryPoint::class.java,
        ).clientAttachmentDownloader()

    /**
     * E2E — the peer repository, notice store and probe manager, via the
     * entry point (the constructor is at the Detekt 20-parameter cap).
     * Throws when Hilt cannot serve it (JVM unit tests with a mocked
     * context) — callers catch.
     */
    private fun e2eEntryPoint(): E2eThreadEntryPoint =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            E2eThreadEntryPoint::class.java,
        )

    /**
     * Round 71 — tablet typing send: the client sender, via the
     * entry point (the constructor is at the Detekt 20-parameter
     * cap). Null when Hilt cannot serve it (JVM unit tests with
     * a mocked context) — the caller treats that as a failed send.
     */
    private fun clientTypingSenderOrNull(): ClientTypingSender? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ClientTypingSenderEntryPoint::class.java,
            ).clientTypingSender()
        }.getOrNull()

    /**
     * Round 72 — tablet presence send: the client sender, via the
     * entry point (the constructor is at the Detekt 20-parameter
     * cap). Null when Hilt cannot serve it (JVM unit tests with
     * a mocked context) — the caller treats that as a failed send.
     */
    private fun clientPresenceSenderOrNull(): ClientPresenceSender? =
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ClientPresenceSenderEntryPoint::class.java,
            ).clientPresenceSender()
        }.getOrNull()

    /**
     * Round 67 — presence: the sender and the store, via the
     * entry point (the constructor is at the Detekt 20-parameter
     * cap). Throws when Hilt cannot serve it (JVM unit tests with
     * a mocked context) — callers catch.
     */
    private fun presenceEntryPoint(): PresenceEntryPoint =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            PresenceEntryPoint::class.java,
        )

    /** Round 67 — the presence store, or null when Hilt cannot serve it. */
    private fun presenceManagerOrNull(): PresenceManager? =
        runCatching { presenceEntryPoint() }.getOrNull()?.presenceManager()

    /**
     * E2E — manual probe retry from the Details panel (round 41): the
     * user asked to retry the key exchange, so one probe goes out now
     * (bypassing the budget and the discovery toggle — the tap is
     * explicit consent for this one probe). In hub mode the probe
     * goes out locally; in client mode (gap 8) the tablet has no
     * radio, so the retry rides the `retry_e2e_probe` frame to the
     * hub ([retryE2eProbeOn]) and the hub's answer drives the same
     * snackbar. The panel renders its encryption row in client
     * mode since gap 7, so this fires there now.
     *
     * Desktop encryption-box update — result-aware: a retry that
     * did not send (gated, or the radio refused) used to leave the
     * user with no feedback at all (only the error-log entry), so
     * the outcome now shows as a snackbar ([e2eRetryNotice]); a
     * send that spent the last budget slot names the reset in
     * Settings → Advanced.
     */
    fun retryE2eProbe() {
        retryE2eProbeOn(HandshakeChannel.DATA_SMS)
    }

    /**
     * E2E — manual probe retry over regular SMS (round 45): the
     * Details panel "Send via SMS" button. Same shape as
     * [retryE2eProbe], but the probe travels as one `RLYH:` text —
     * for peers whose data SMS never arrive. In client mode (gap
     * 8) it rides the `retry_e2e_probe` frame with method
     * `"alternate"` ([retryE2eProbeOn]). Result-aware like
     * [retryE2eProbe] (desktop encryption-box update).
     */
    fun retryE2eProbeViaSms() {
        retryE2eProbeOn(HandshakeChannel.TEXT_SMS)
    }

    /**
     * Shared result-aware core of the two manual retries: runs the
     * detailed retry off the main thread (the SMS send is a
     * blocking call) and shows the outcome's snackbar, if any. An
     * entry-point failure (JVM unit tests, where Hilt cannot
     * serve it) stays silent, like before.
     */
    private fun retryE2eProbeOn(channel: HandshakeChannel) {
        viewModelScope.launch {
            if (_state.value.isClientMode) {
                retryE2eProbeClient(channel)
                return@launch
            }
            val result = runCatching {
                withContext(io) {
                    e2eEntryPoint().probeManager().retryProbeDetailed(conversationId, channel)
                }
            }.onFailure {
                timber.log.Timber.w(
                    it,
                    "ThreadViewModel: e2e manual probe retry failed (channel=$channel)",
                )
            }.getOrNull() ?: return@launch
            e2eRetryNotice(result)?.let { notice ->
                _events.tryEmit(
                    Event.ShowSnackbar(
                        message = context.getString(notice.messageRes),
                        isError = notice.isError,
                    ),
                )
            }
        }
    }

    /**
     * Gap 8 — the client-mode half of [retryE2eProbeOn]: the
     * tablet has no radio, so the retry goes to the hub as one
     * `retry_e2e_probe` frame ([SyncProtocol.RetryE2eProbe]) —
     * `DATA_SMS` rides method `"standard"`, `TEXT_SMS` rides
     * `"alternate"` — and the hub's `action_result` (mapped to
     * the hub path's own `ProbeResult` by the sender) drives the
     * same snackbar ([e2eRetryNotice]): a plain send shows
     * nothing (the panel flips to "Checking if…" once the
     * mirrored peer state follows), a refusal shows its reason,
     * and an offline / timed-out send shows the send-failed
     * notice. An entry-point failure (JVM unit tests, where
     * Hilt cannot serve it) stays silent, like the hub path.
     */
    private suspend fun retryE2eProbeClient(channel: HandshakeChannel) {
        val sender = clientActionSenderOrNull() ?: return
        val method = when (channel) {
            HandshakeChannel.DATA_SMS -> SyncProtocol.RetryE2eProbe.METHOD_STANDARD
            HandshakeChannel.TEXT_SMS -> SyncProtocol.RetryE2eProbe.METHOD_ALTERNATE
        }
        val outcome = sender.retryE2eProbe(conversationId, method)
        e2eRetryNotice(outcome)?.let { notice ->
            _events.tryEmit(
                Event.ShowSnackbar(
                    message = context.getString(notice.messageRes),
                    isError = notice.isError,
                ),
            )
        }
    }

    /**
     * Deleting an incomplete chunked transfer mid-send/receive
     * must tombstone it like the cancel X does (Kristin
     * 2026-12-09): without this the dispatch loop kept sending
     * after the rows erased, and the remnant chunk rows synced
     * to desktop as a stuck sending tile. A transfer the thread
     * already holds complete is left alone — deleting its local
     * copy must not stop peer missing-chunk recovery.
     */
    private fun tombstoneDeletedTransfers(transferIds: Set<String>) {
        if (transferIds.isEmpty()) return
        val present = mutableMapOf<String, MutableSet<Int>>()
        val totals = mutableMapOf<String, Int>()
        val refs = _state.value.messages.flatMap { it.attachments }
            .mapNotNull {
                com.relay.sms.data.stickers.parseChunkTransfer(it.fileName)
            }
            .filter { it.transferId in transferIds }
        for (ref in refs) {
            present.getOrPut(ref.transferId) { mutableSetOf() } += ref.index
            totals[ref.transferId] = ref.total
        }
        for (transferId in transferIds) {
            val total = totals[transferId]
            if (total == null || (present[transferId]?.size ?: 0) < total) {
                hdCancelStore.cancel(transferId)
                chunkRetainedStore.delete(transferId)
            }
        }
    }

    /**
     * E2E edit/delete — "Delete for me". Hub mode deletes the
     * local copy and forwards the deletion to linked devices
     * (broadcast + tombstone, so an offline device reconciles
     * on reconnect). Client mode asks the hub to delete its
     * copy; the hub's broadcast removes the row here and on
     * every other linked device, and a refusal/offline answer
     * keeps the row and says so.
     */
    fun deleteMessage(messageId: Long, chunkTransferIds: Set<String> = emptySet()) {
        tombstoneDeletedTransfers(chunkTransferIds)
        viewModelScope.launch {
            if (_state.value.isClientMode) {
                val outcome = clientActionSenderOrNull()
                    ?.deleteMessage(messageId, MessageDeleteScope.ME)
                    ?: Outcome.Failure(AppError.ClientOffline)
                if (outcome is Outcome.Failure) showDeleteFailed()
                return@launch
            }
            val conversationId = _state.value.messages
                .firstOrNull { it.id == messageId }?.conversationId
                ?: repo.findMessageById(messageId)?.conversationId
                ?: conversationId
            // Every erased chunk row forwards in ONE batch frame,
            // so linked devices drop the transfer whole.
            val erased = repo.deleteMessage(messageId, chunkTransferIds)
            mutationEntryPointOrNull()?.mutationForwarder()
                ?.onMessagesDeleted(erased.map { it to conversationId })
        }
    }

    /**
     * E2E edit/delete — "Delete for everyone" (the menu offers
     * it only on an eligible message). Hub mode applies through
     * the mutation manager and forwards the deletion to linked
     * devices; client mode awaits the hub's verdict over the
     * link. A failure keeps the message and says so.
     */
    fun deleteMessageForEveryone(
        messageId: Long,
        chunkTransferIds: Set<String> = emptySet(),
    ) {
        tombstoneDeletedTransfers(chunkTransferIds)
        viewModelScope.launch {
            if (_state.value.isClientMode) {
                val outcome = clientActionSenderOrNull()
                    ?.deleteMessage(messageId, MessageDeleteScope.EVERYONE)
                    ?: Outcome.Failure(AppError.ClientOffline)
                if (outcome is Outcome.Failure) showDeleteFailed()
                return@launch
            }
            val entryPoint = mutationEntryPointOrNull()
            val outcome = entryPoint?.let {
                runCatching { it.mutationManager().deleteForEveryone(messageId) }
                    .getOrNull()
            } ?: Outcome.Failure(AppError.Validation("delete unavailable"))
            // The applier already forwarded every erased row as
            // one batch; nothing per-row follows it.
            if (outcome is Outcome.Failure) showDeleteFailed()
        }
    }

    /** E2E edit/delete — the delete-failed snackbar (the message stays). */
    private fun showDeleteFailed() {
        _events.tryEmit(
            Event.ShowSnackbar(
                context.getString(com.relay.sms.R.string.thread_delete_message_failed),
                isError = true,
            ),
        )
    }

    /**
     * Media delete-for-everyone for a whole collapsed HD image
     * group: each member transfer deletes for everyone in turn
     * (the dialog offered it only when every member is
     * eligible). A partial failure keeps the failed members and
     * says so — never a silent half-delete claim.
     */
    fun deleteChunkedGroupForEveryone(
        memberIds: List<Long>,
        chunkTransferIds: Set<String> = emptySet(),
    ) {
        tombstoneDeletedTransfers(chunkTransferIds)
        viewModelScope.launch {
            var failed = false
            if (_state.value.isClientMode) {
                val sender = clientActionSenderOrNull()
                if (sender == null) {
                    failed = true
                } else {
                    val outcome = sender.deleteMessages(
                        memberIds,
                        MessageDeleteScope.EVERYONE,
                    )
                    if (outcome is Outcome.Failure) failed = true
                }
            } else {
                val entryPoint = mutationEntryPointOrNull()
                if (entryPoint == null) {
                    failed = true
                } else {
                    val outcome = runCatching {
                        entryPoint.mutationManager().deleteManyForEveryone(memberIds)
                    }.getOrNull()
                    if (outcome !is Outcome.Success) failed = true
                }
            }
            if (failed) showDeleteFailed()
        }
    }

    /**
     * Deletes a whole collapsed HD image group as ONE batch
     * removal: every member transfer expands first, then all
     * rows erase in a single transaction (client mode: one
     * batch command to the hub, whose batch broadcast removes
     * the rows here).
     */
    fun deleteChunkedGroup(members: List<Pair<Long, Set<String>>>) {
        tombstoneDeletedTransfers(members.flatMap { it.second }.toSet())
        viewModelScope.launch {
            if (_state.value.isClientMode) {
                val sender = clientActionSenderOrNull()
                val outcome = sender?.deleteMessages(
                    members.map { it.first },
                    MessageDeleteScope.ME,
                )
                if (sender == null || outcome is Outcome.Failure) showDeleteFailed()
                return@launch
            }
            // One batch erase for every member transfer, one
            // batch forward: the group vanishes whole here and
            // on linked devices.
            val erased = repo.deleteMessages(
                members.map { it.first },
                members.flatMap { it.second }.toSet(),
            )
            mutationEntryPointOrNull()?.mutationForwarder()
                ?.onMessagesDeleted(erased.map { it to conversationId })
        }
    }

    /**
     * v1.26.1 (audit F2) — bascule « favori ». Le drapeau est déjà respecté par la purge
     * automatique (`DELETE … AND starred = 0`) : c'est le geste qui manquait.
     */
    fun toggleMessageStarred(messageId: Long, starred: Boolean) {
        viewModelScope.launch { repo.setMessageStarred(messageId, starred) }
    }

    /**
     * v1.12.0 — Déplace la conversation courante DANS le coffre ou L'EN
     * SORT depuis l'overflow ThreadScreen. Délègue à
     * [ToggleConversationStateUseCase.requestMoveToVault] qui check
     * `AppLockState` (refuse PanicDecoy + Locked).
     * Émet un snackbar `ShowSnackbar` de confirmation succès / échec.
     *
     * v1.27.2 (audit externe 2026-08-04 #3) — le déplacement n'arme PLUS la
     * session coffre, et la SORTIE du coffre exige une session coffre déjà
     * déverrouillée (AppError.Locked sinon — le `when` ci-dessous affiche déjà
     * le message « session verrouillée » pour ce cas).
     *
     * En PanicDecoy, l'overflow item est masqué côté UI (cf. `state.isPanicDecoy`)
     * — defense in depth : le UseCase refuse aussi en domain.
     */
    fun moveCurrentConversationToVault(intoVault: Boolean) {
        viewModelScope.launch {
            val outcome = toggleConvState.requestMoveToVault(conversationId, intoVault)
            // v1.12.0 audit B3 — différencier l'échec "session verrouillée"
            // (AppError.Locked, retourné par requestMoveToVault si lockState
            // = Locked ou PanicDecoy) du failure générique : message UX clair
            // au lieu d'un "Déplacement échoué" ambigu.
            val msgRes = when (outcome) {
                is com.relay.sms.core.result.Outcome.Success ->
                    if (intoVault) {
                        com.relay.sms.R.string.vault_move_in_done
                    } else {
                        com.relay.sms.R.string.vault_move_out_done
                    }
                is com.relay.sms.core.result.Outcome.Failure -> when (outcome.error) {
                    is com.relay.sms.core.result.AppError.Locked ->
                        com.relay.sms.R.string.error_session_locked
                    else ->
                        if (intoVault) {
                            com.relay.sms.R.string.vault_move_in_failed
                        } else {
                            com.relay.sms.R.string.vault_move_out_failed
                        }
                }
            }
            _events.tryEmit(
                Event.ShowSnackbar(
                    message = context.getString(msgRes),
                    isError = outcome is com.relay.sms.core.result.Outcome.Failure,
                ),
            )
        }
    }

    /**
     * v1.11.0 — Sujet 5 apparence : couleur bulle sortante + avatar custom
     * (URI `content://` persistée par l'appelant via
     * `takePersistableUriPermission`). `null` sur un argument = reset à la
     * valeur par défaut.
     */
    /** v1.28.3 — nommer le groupe ; la normalisation est dans le use case. */
    fun renameGroup(raw: String?) {
        viewModelScope.launch {
            toggleConvState.rename(conversationId, raw)
            // Round 72 — on a linked device the local rename above
            // is only the optimistic write (the use case never
            // broadcasts from client mode): the `rename_conversation`
            // frame tells the hub, which normalizes, stores, and
            // broadcasts the name to the group's Relay members —
            // and the normalized name comes back through the usual
            // `conversation_updated` push. Fire-and-forget: a frame
            // that cannot go out leaves the optimistic name in
            // place until the next sync corrects it.
            if (_state.value.isClientMode) {
                runCatching {
                    clientActionSenderOrNull()?.renameConversation(conversationId, raw)
                }
            }
            _events.tryEmit(Event.ShowSnackbar(context.getString(com.relay.sms.R.string.group_renamed)))
        }
    }

    /**
     * v1.28.4 — dans un groupe, chaque bulle reçue nomme SON expéditeur, pas le groupe. Les noms
     * sont résolus par adresse BRUTE de message, une fois par adresse : c'est la clé que l'écran
     * possède, et `lookupByPhone` applique déjà la règle de rapprochement des numéros.
     */
    private fun resoudreNomsDesExpediteurs(msgs: List<Message>) {
        val connus = _state.value.memberNames
        val inconnus = msgs.asSequence()
            .filter { it.isIncoming }
            .map { it.address }
            .filter { it.isNotBlank() && it !in connus }
            .distinct()
            .toList()
        if (inconnus.isEmpty()) return
        viewModelScope.launch {
            val noms = inconnus.mapNotNull { a ->
                runCatching { contactRepo.lookupByPhone(a)?.displayName }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { a to it }
            }.toMap()
            if (noms.isNotEmpty()) {
                _state.update { it.copy(memberNames = it.memberNames + noms) }
                refreshTypingSenderNames()
                // Round 72 — a name that arrived also renames a
                // group-presence member (same member-names map).
                refreshGroupPresence()
            }
        }
    }

    /**
     * Round 65 — resolves the display names for the addresses
     * currently typing in this group ([UiState
     * .typingSenderAddresses]) from the member names the bubbles
     * use ([UiState.memberNames], keyed by raw address), with a
     * contact lookup for a sender not yet known — a typing sender
     * has no bubble yet, so their name would never have been
     * resolved. A name falls back to the raw address (the same
     * fallback the bubbles use). The lookup merges into
     * [UiState.memberNames] too, so a later bubble from that
     * sender already has its name. Canonical-form matching:
     * the sender addresses are canonical, the member names are
     * keyed by raw address, so each lookup tries the canonical
     * address itself and the raw member addresses that
     * canonicalise to it.
     */
    private fun refreshTypingSenderNames() {
        val current = _state.value
        val addresses = current.typingSenderAddresses
        if (addresses.isEmpty()) {
            if (current.typingSenderNames.isNotEmpty()) {
                _state.update { it.copy(typingSenderNames = emptyList()) }
            }
            return
        }
        val names = current.memberNames
        val byCanonical = names.entries
            .groupBy({ it.key.canonicalPhone() }, { it.value })
            .mapValues { it.value.first() }
        val known = addresses.map { a -> a to byCanonical[a] }.toMap()
        val resolved = known.filterValues { it != null }.mapValues { it.value!! }
        if (resolved.size == addresses.size) {
            val ordered = addresses.map { resolved.getValue(it) }
            if (ordered != current.typingSenderNames) {
                _state.update { it.copy(typingSenderNames = ordered) }
            }
            return
        }
        val missing = addresses.filter { it !in resolved }
        viewModelScope.launch {
            val lookedUp = missing.mapNotNull { a ->
                runCatching { contactRepo.lookupByPhone(a)?.displayName }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { a to it }
            }.toMap()
            _state.update { state ->
                val mergedNames = if (lookedUp.isNotEmpty()) state.memberNames + lookedUp else state.memberNames
                val ordered = state.typingSenderAddresses.map { a ->
                    mergedNames.entries.firstOrNull { it.key.canonicalPhone() == a }?.value
                        ?: lookedUp[a]
                        ?: a
                }
                state.copy(memberNames = mergedNames, typingSenderNames = ordered)
            }
            // Round 72 — a name that arrived also renames a
            // group-presence member (same member-names map).
            refreshGroupPresence()
        }
    }

    fun setAppearance(bubbleColorArgb: Int?, avatarUri: String?, bubbleGradientId: String? = null) {
        viewModelScope.launch {
            val previous = _state.value.conversation
            toggleConvState.setAppearance(conversationId, bubbleColorArgb, avatarUri, bubbleGradientId)
            // Round 57 — a NEW avatar on a 1:1 thread also lands on
            // the system contact (so it survives deleting the app).
            // The appearance dialog passes the avatar through
            // untouched when only the colour changes, so an
            // unchanged URI writes nothing back; groups have no
            // single contact, and client mode defers the write to
            // the V2 `set_contact_photo` frame.
            val newAvatarUri = avatarUri?.takeIf { it != previous?.avatarUri }
            val address = previous?.takeIf { !it.isGroup }?.firstAddress?.raw
            if (newAvatarUri != null && address != null && !_state.value.isClientMode) {
                writeBackAvatarPhoto(address, newAvatarUri)
            } else {
                _events.tryEmit(
                    Event.ShowSnackbar(context.getString(com.relay.sms.R.string.appearance_saved)),
                )
            }
        }
    }

    /**
     * Round 71 (item 15) — applies the Background section's choice
     * from the picker. The image is downscaled and stored first
     * ([ChatBackgroundStore]); only a successful store reaches the
     * Room write, so a failed pick leaves the old background
     * untouched. A solid colour or a clear also deletes the stored
     * image file. Round 72 — the write syncs: the use case's sink
     * carries the new background to the other devices (the hub
     * broadcasts it, a linked device sends it to the hub as
     * `set_chat_background`), in hub mode and in client mode
     * alike. The store is built from the injected context,
     * like [recentReactionsStore]: the constructor is at the
     * Detekt 20-parameter limit.
     */
    private val backgroundStore =
        com.relay.sms.ui.appearance.ChatBackgroundStore(context.filesDir)

    fun applyBackgroundChoice(choice: com.relay.sms.ui.theme.BackgroundChoice) {
        viewModelScope.launch {
            when (choice) {
                com.relay.sms.ui.theme.BackgroundChoice.None -> {
                    backgroundStore.delete(conversationId)
                    toggleConvState.setBackground(conversationId, null, null, null)
                    showAppearanceSaved()
                }
                is com.relay.sms.ui.theme.BackgroundChoice.SolidColor -> {
                    backgroundStore.delete(conversationId)
                    toggleConvState.setBackground(conversationId, null, choice.argb, null)
                    showAppearanceSaved()
                }
                is com.relay.sms.ui.theme.BackgroundChoice.NewImage -> {
                    val path = kotlinx.coroutines.withContext(io) {
                        context.contentResolver.openInputStream(choice.uri)?.use { stream ->
                            backgroundStore.saveImage(conversationId, stream)
                        }
                    }
                    if (path == null) {
                        _events.tryEmit(
                            Event.ShowSnackbar(
                                context.getString(
                                    com.relay.sms.R.string.appearance_background_save_failed,
                                ),
                            ),
                        )
                    } else {
                        toggleConvState.setBackground(
                            conversationId,
                            path,
                            null,
                            choice.brightness,
                        )
                        showAppearanceSaved()
                    }
                }
                is com.relay.sms.ui.theme.BackgroundChoice.KeepImage -> {
                    val currentPath = _state.value.conversation?.backgroundImagePath
                    if (currentPath != null) {
                        toggleConvState.setBackground(
                            conversationId,
                            currentPath,
                            null,
                            choice.brightness,
                        )
                        showAppearanceSaved()
                    }
                }
            }
        }
    }

    private fun showAppearanceSaved() {
        _events.tryEmit(
            Event.ShowSnackbar(context.getString(com.relay.sms.R.string.appearance_saved)),
        )
    }

    /**
     * Round 57 — one local avatar's write-back, after the
     * Relay-local save: the photo lands on the system contact
     * ([ContactPhotoWriteResult.Ok]), or the Relay-local avatar
     * stands and the snackbar says why (no contact for the
     * number, the photo could not be saved). A missing
     * WRITE_CONTACTS grant parks the write and asks the screen
     * to request it — the grant retries, a denial keeps
     * Relay-local and says so.
     */
    private suspend fun writeBackAvatarPhoto(address: String, avatarUri: String) {
        when (photoWriteBack.writeBackPhoto(address, avatarUri)) {
            ContactPhotoWriteResult.Ok -> {
                refreshContactPhoto()
                _events.tryEmit(
                    Event.ShowSnackbar(context.getString(com.relay.sms.R.string.contact_photo_saved)),
                )
            }
            ContactPhotoWriteResult.NotFound -> _events.tryEmit(
                Event.ShowSnackbar(context.getString(com.relay.sms.R.string.contact_photo_no_contact)),
            )
            ContactPhotoWriteResult.NoPermission -> {
                pendingPhotoWriteBack = address to avatarUri
                _events.tryEmit(Event.RequestContactsWritePhoto)
            }
            ContactPhotoWriteResult.Failed -> _events.tryEmit(
                Event.ShowSnackbar(
                    message = context.getString(com.relay.sms.R.string.contact_photo_save_failed),
                    isError = true,
                ),
            )
        }
    }

    /** WRITE_CONTACTS was just granted: retry the photo write-back that waited on it. */
    fun retryPendingPhotoWriteBack() {
        val pending = pendingPhotoWriteBack ?: return
        pendingPhotoWriteBack = null
        viewModelScope.launch { writeBackAvatarPhoto(pending.first, pending.second) }
    }

    /** WRITE_CONTACTS was denied: the Relay-local avatar stands; say so, once. */
    fun onContactsWriteDenied() {
        if (pendingPhotoWriteBack == null) return
        pendingPhotoWriteBack = null
        viewModelScope.launch {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.contact_photo_needs_permission),
                ),
            )
        }
    }

    // ──────────────────────────── Voice MMS composer ────────────────────────────

    /**
     * Starts a new recording. Caller must have already obtained [android.Manifest.permission.RECORD_AUDIO]
     * — the underlying [MediaRecorder] would otherwise emit a SecurityException and the use case
     * surfaces it as [AppError.Permission].
     *
     * If the user happens to be Reviewing a previous recording, that recording is discarded
     * (file deleted, playback stopped) before the new one starts.
     */
    fun startVoiceRecording() {
        if (_state.value.voice is VoiceState.Recording) return
        discardVoiceDraft()
        _state.update { it.copy(voice = VoiceState.Recording(elapsedMs = 0, amplitude = 0)) }
        recorderJob = viewModelScope.launch {
            voiceRecorder.record().collect { event ->
                when (event) {
                    is VoiceRecorder.Event.Tick -> _state.update { st ->
                        if (st.voice is VoiceState.Recording) {
                            st.copy(voice = VoiceState.Recording(event.elapsedMs, event.amplitude))
                        } else {
                            st
                        }
                    }
                    is VoiceRecorder.Event.Completed -> {
                        _state.update {
                            it.copy(
                                voice = VoiceState.Reviewing(
                                    file = event.result.file,
                                    durationMs = event.result.durationMs,
                                    sizeBytes = event.result.sizeBytes,
                                    mimeType = event.result.mimeType,
                                ),
                            )
                        }
                        if (event.cappedByLimit) {
                            _events.tryEmit(Event.ShowSnackbar(snackMaxDuration()))
                        }
                    }
                    is VoiceRecorder.Event.Failed -> {
                        _state.update { it.copy(voice = VoiceState.Idle) }
                        _events.tryEmit(Event.SendError(event.error))
                    }
                }
            }
        }
    }

    /** Asks the recorder to stop. Result will appear as [VoiceState.Reviewing] via the Flow. */
    fun stopVoiceRecording() {
        if (_state.value.voice !is VoiceState.Recording) return
        voiceRecorder.stop()
    }

    /**
     * Discards the active recording (Recording or Reviewing). Deletes the audio file and stops
     * any in-progress playback. Idempotent.
     */
    fun discardVoiceDraft() {
        playbackController.stop()
        when (val v = _state.value.voice) {
            is VoiceState.Recording -> voiceRecorder.cancel()
            is VoiceState.Reviewing -> v.file.delete()
            VoiceState.Idle -> Unit
        }
        recorderJob?.cancel()
        recorderJob = null
        _state.update { it.copy(voice = VoiceState.Idle) }
    }

    /** Toggles playback of any audio source, keyed for the controller's single-clip-at-a-time guarantee. */
    fun togglePlayback(key: String, uri: Uri) {
        playbackController.toggle(key, uri)
    }

    /** Seeks within whichever clip is currently active in the playback controller. */
    fun seekPlaybackTo(positionMs: Int) {
        playbackController.seekTo(positionMs)
    }

    /** Convenience for the composer preview — keyed on the recording's absolute path. */
    fun togglePreviewPlayback() {
        val r = _state.value.voice as? VoiceState.Reviewing ?: return
        playbackController.toggle(r.file.absolutePath, Uri.fromFile(r.file))
    }

    fun seekPreviewTo(positionMs: Int) {
        if (_state.value.voice !is VoiceState.Reviewing) return
        playbackController.seekTo(positionMs)
    }

    /**
     * Sends the reviewed audio clip as an MMS to the conversation's recipients. On failure the
     * draft is preserved so the user can retry; on success the audio file's ownership transfers
     * to the AttachmentEntity and the composer returns to Idle.
     */
    fun sendVoiceMms() {
        if (vaultMessageBlocked()) return
        if (_state.value.conversation == null) return
        if (_state.value.voice !is VoiceState.Reviewing) return
        if (_state.value.isSendingVoice) return
        viewModelScope.launch {
            val confirm = cachedSettings.value.sending.confirmBeforeBroadcast
            if (confirm) {
                _state.update { it.copy(pendingVoiceConfirm = true) }
            } else {
                doSendVoice()
            }
        }
    }

    /** Confirms and actually dispatches the staged voice recording. */
    fun confirmPendingVoice() {
        if (!_state.value.pendingVoiceConfirm) return
        _state.update { it.copy(pendingVoiceConfirm = false) }
        viewModelScope.launch { doSendVoice() }
    }

    /** Dismisses the voice confirm dialog without sending — the recording stays in Reviewing. */
    fun cancelPendingVoice() {
        _state.update { it.copy(pendingVoiceConfirm = false) }
    }

    private suspend fun doSendVoice() {
        val conv = _state.value.conversation ?: return
        val reviewing = _state.value.voice as? VoiceState.Reviewing ?: return
        // Round 71 — no length limit by default: a long recording
        // can grow past the carrier's 280 KB MMS cap. Refuse it
        // HERE, with the specific message, instead of letting the
        // carrier drop it silently — the same shape as the
        // attachment cap re-check in `dispatchPendingAttachments`.
        // The draft stays in Reviewing (not deleted, still
        // playable) so the user can listen, then discard and
        // re-record shorter — or turn the limit switch on. This
        // fires before EITHER dispatch branch, so hub and client
        // mode share the message (the client branch would
        // otherwise surface the generic attach-cap refusal via
        // `MediaBudget`). The use case itself refuses again as a
        // backstop (`SendVoiceMmsUseCase.refusPrealable`).
        if (reviewing.sizeBytes > carrierPayloadCapBytes()) {
            _events.tryEmit(Event.ShowSnackbar(snackVoiceTooLarge()))
            return
        }
        _state.update { it.copy(isSendingVoice = true) }
        playbackController.stop()
        // Client mode C5 — a voice send from a linked device goes
        // through the router (S20), not the voice use case: the
        // router's client branch prepares + uploads the recording,
        // then sends it with the `attachments` array. The voice use
        // case stays hub-only (it bypasses the router).
        val res = if (_state.value.isClientMode) {
            envoyer.invoke(
                conv.addresses,
                "",
                attachments = listOf(
                    SendMediaMmsUseCase.AttachmentPayload(
                        file = reviewing.file,
                        mimeType = reviewing.mimeType,
                        durationMs = reviewing.durationMs,
                    ),
                ),
                conversationId = conversationId,
            )
        } else {
            sendVoiceMms.invoke(
                recipients = conv.addresses,
                echoInGroup = conv.isGroup,
                groupMms = cachedSettings.value.sending.groupMms,
                audioFile = reviewing.file,
                mimeType = reviewing.mimeType,
                durationMs = reviewing.durationMs,
            )
        }
        when (res) {
            is Outcome.Success -> {
                _state.update { it.copy(voice = VoiceState.Idle, isSendingVoice = false) }
                // v1.28.3 (F21) — idem sur la voie vocale, troisieme chemin d'envoi.
                if (res.value.isComplete) {
                    _events.tryEmit(Event.ShowSnackbar(snackVoiceSent()))
                } else {
                    _events.tryEmit(
                        Event.PartialSend(
                            sent = res.value.dispatched.size,
                            failed = res.value.failed.size,
                            blocked = res.value.blocked.size,
                        ),
                    )
                }
            }
            is Outcome.Failure -> {
                _state.update { it.copy(isSendingVoice = false) }
                _events.tryEmit(Event.SendError(res.error))
            }
        }
    }

    // ──────────────────────────── Misc ────────────────────────────

    fun exportToPdf() {
        if (_state.value.isExporting) return
        _state.update { it.copy(isExporting = true) }
        viewModelScope.launch {
            when (val r = exportPdf.invoke(conversationId)) {
                is Outcome.Success -> _events.tryEmit(Event.PdfReady(Uri.parse(r.value.shareUri), r.value.pages))
                // v1.6.1 (audit QUAL-07) — string localisée (avant : "PDF export failed"
                // affiché en anglais même sur device FR — regression i18n).
                is Outcome.Failure -> _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(com.relay.sms.R.string.snack_pdf_export_failed),
                        isError = true,
                    ),
                )
            }
            _state.update { it.copy(isExporting = false) }
        }
    }

    fun requestAddContact() {
        val addr = _state.value.conversation?.addresses?.firstOrNull()?.raw ?: return
        _events.tryEmit(Event.OpenAddContact(addr))
    }

    /**
     * "Edit contact" in the details panel (round 42): the thread's
     * number is already saved, so the system editor opens on THAT
     * person's card — `ACTION_EDIT` with the contact URI, not the
     * `ACTION_INSERT_OR_EDIT` selector [requestAddContact] uses
     * (without a URI, the Contacts app opens the whole list).
     * The contact is re-looked-up on tap (fresh, like
     * [openMemberContact]): if it was deleted since the thread
     * loaded, or the lookup fails (`READ_CONTACTS` denied throws
     * `SecurityException`), fall back to the add flow — better
     * than nothing, and never a crash.
     */
    fun requestEditContact() {
        val addr = _state.value.conversation?.addresses?.firstOrNull()?.raw ?: return
        viewModelScope.launch {
            val contactId = com.relay.sms.core.result
                .runCatchingCancellable { contactRepo.lookupByPhone(addr) }
                .getOrNull()?.id
            _events.tryEmit(
                if (contactId != null) {
                    Event.OpenEditContact(contactId)
                } else {
                    Event.OpenAddContact(addr)
                },
            )
        }
    }

    fun requestCreateContact() {
        val addr = _state.value.conversation?.addresses?.firstOrNull()?.raw ?: return
        _events.tryEmit(Event.OpenCreateContact(addr))
    }

    /**
     * A group member tap in the details panel: a saved contact
     * opens in the system editor on THAT person's card
     * (`ACTION_EDIT` + contact URI, like [requestEditContact]),
     * an unknown number opens a blank contact form prefilled
     * with the number. The lookup decides which — `memberNames`
     * only covers members who sent a message, so it cannot
     * answer "is this a contact" for the whole member list.
     * A failed lookup (`READ_CONTACTS` denied throws
     * `SecurityException`) falls back to the create flow —
     * better than nothing, and never a crash.
     */
    fun openMemberContact(rawAddress: String) {
        viewModelScope.launch {
            val contactId = com.relay.sms.core.result
                .runCatchingCancellable { contactRepo.lookupByPhone(rawAddress) }
                .getOrNull()?.id
            _events.tryEmit(
                if (contactId != null) {
                    Event.OpenEditContact(contactId)
                } else {
                    Event.OpenCreateContact(rawAddress)
                },
            )
        }
    }

    fun requestCall() {
        val addr = _state.value.conversation?.addresses?.firstOrNull()?.raw ?: return
        _events.tryEmit(Event.OpenDialer(addr))
    }

    /**
     * Blocks every address of the current conversation. **The conversation is KEPT**, grouped
     * under « Bloqués » in the list.
     *
     * ⚠️ v1.28.12 (relecture externe du 2026-09-17) — cette première ligne disait
     * « AND deletes the conversation locally », ce qui n'est plus vrai depuis la v1.25.3 : la
     * suppression a été retirée trois paragraphes plus bas, et la phrase d'ouverture est
     * restée. Elle avait été recopiée dans l'aide de l'application
     * (`about_help_block_step1`), qui promettait donc à l'utilisateur que son historique
     * était effacé alors qu'il ne l'était pas — sur une application qui porte un coffre et
     * une session leurre, c'est une promesse qu'on ne fait pas à tort.
     *
     * Le KDoc d'origine (v1.2.5) décrivait le comportement inverse, et il est conservé en
     * dessous parce qu'il explique l'aller-retour.
     *
     * v1.25.3 (audit H15) — l'`Outcome` de [BlockNumberUseCase] était purement ignoré et la
     * boucle n'isolait pas ses erreurs. Deux conséquences : une `SecurityException` du
     * `BlockedNumberContract` système sur le premier destinataire faisait sauter le blocage des
     * suivants **et** la suppression de la conversation ; et dans tous les cas l'utilisateur
     * voyait « Numéro(s) bloqué(s) » alors que rien n'avait été bloqué. On isole chaque adresse,
     * et on ne supprime la conversation — geste irréversible — que si au moins un blocage a
     * réellement abouti.
     */
    fun unblockPlainGroup() {
        viewModelScope.launch {
            if (_state.value.isClientMode) {
                toggleConvState.setBlocked(conversationId, false)
            } else {
                mutationEntryPointOrNull()?.groupLeaveManager()
                    ?.unblockPlain(conversationId)
            }
        }
    }

    fun blockSenders(onDone: () -> Unit = {}) {
        val addresses = _state.value.conversation?.addresses ?: return
        // Client mode C3 — block via the hub (one `set_blocked` frame
        // for the conversation); the per-address telephony block list
        // is hub-only.
        if (_state.value.isClientMode) {
            viewModelScope.launch {
                when (val res = toggleConvState.setBlocked(conversationId, true)) {
                    is Outcome.Success -> {
                        _events.tryEmit(Event.ShowSnackbar(snackNumbersBlocked()))
                        onDone()
                    }
                    is Outcome.Failure -> _events.tryEmit(Event.SendError(res.error))
                }
            }
            return
        }
        viewModelScope.launch {
            val blocked = addresses.count { addr ->
                runCatching { blockNumber.invoke(addr.raw) }
                    .onFailure { timber.log.Timber.w(it, "blockSenders: block threw for one address") }
                    .getOrNull() is Outcome.Success
            }
            // v1.25.3 — bloquer ne SUPPRIME plus la conversation. Le `delete()` datait de la
            // v1.2.5, quand un blocage laissait le fil visible dans la liste ; il avait ensuite
            // doublonné avec un masquage, puis survécu à son retrait. Il était donc redondant —
            // et irréversible, alors que le marquage se défait d'un simple déblocage.
            // v1.25.4 — `ConversationRepositoryImpl.observeAll` ne masque plus rien : il pose
            // `Conversation.blocked` et la liste regroupe ces fils sous « Bloqués ».
            when {
                blocked == addresses.size -> {
                    _events.tryEmit(Event.ShowSnackbar(snackNumbersBlocked()))
                    onDone()
                }
                // Blocage partiel : le fil reste visible (le filtre exige que TOUTES les adresses
                // soient bloquées), ce qui est cohérent — un participant peut encore écrire.
                blocked > 0 -> _events.tryEmit(
                    Event.ShowSnackbar(snackBlockPartial(blocked, addresses.size)),
                )
                else -> _events.tryEmit(Event.ShowSnackbar(snackBlockFailed()))
            }
        }
    }

    fun deleteThisConversation(onDeleted: () -> Unit) {
        viewModelScope.launch {
            // v1.28.9 (septième note d'Andrew, point 5) — une conversation du coffre peut être
            // CONSERVÉE : on reste alors dans le fil, et on dit pourquoi. Revenir à la liste aurait
            // fait croire à une suppression qui n'a pas eu lieu.
            val message = when (toggleConvState.delete(conversationId)) {
                com.relay.sms.domain.repository.ConversationDeleteResult.DELETED -> null
                com.relay.sms.domain.repository.ConversationDeleteResult.KEPT_SYSTEM_COPY ->
                    com.relay.sms.R.string.conversations_delete_vault_kept_system
                com.relay.sms.domain.repository.ConversationDeleteResult.KEPT_LOCAL_FAILURE ->
                    com.relay.sms.R.string.conversations_delete_kept_local
            }
            if (message == null) {
                onDeleted()
            } else {
                _events.tryEmit(Event.ShowSnackbar(context.getString(message), isError = true))
            }
        }
    }

    /**
     * v1.29.1 (issue #60) — la conversation n'est « active » (cf. [ActiveConversationTracker]) que
     * tant que son écran est VISIBLE, de ON_START à ON_STOP : `IncomingMessageNotifier` donne alors à
     * la notification d'un message de CETTE conversation un `setTimeoutAfter` court — le son joue,
     * puis la notification s'efface, le message étant déjà sous les yeux.
     *
     * Jusqu'à la 1.29.0, elle était déclarée active dans `init` et ne l'était plus qu'à `onCleared`.
     * Or le ViewModel survit à l'écran éteint et à une autre application au premier plan : la
     * notification d'un message que personne ne voyait disparaissait en 1,5 s.
     */
    /**
     * Feedback round 6 — schedules the one-shot mark-read [MARK_READ_DELAY_MS]
     * after the first window lands. Marking read immediately wrote to Room
     * while the 300 ms open slide was still running, which re-emitted the
     * window and recomposed the whole visible list a second time inside the
     * animation — the glitchy slide-in. The delay lands past the slide and
     * the first scroll-to-bottom, so the re-emission hits a settled list.
     * No-op when already scheduled or done; the job is cancelled by
     * [markReadNow] when the user leaves before the delay elapses.
     */
    private fun scheduleDeferredMarkRead() {
        if (readMarked || deferredMarkReadJob != null) return
        deferredMarkReadJob = viewModelScope.launch {
            delay(MARK_READ_DELAY_MS)
            markRead.invoke(conversationId)
            refreshDisappearingSchedule()
            readMarked = true
            // Round 68 — the local read just landed, so the
            // peer's "Delivered" can become "Read" (see
            // [maybeSendReadReceipt]).
            maybeSendReadReceipt()
        }
    }

    /**
     * Feedback round 6 — marks the conversation read immediately. Called when
     * the thread stops being visible (back navigation, another app in front):
     * the unread badge must already be clear when the conversation list
     * reappears, including when the user leaves before the deferred job in
     * [scheduleDeferredMarkRead] fires. Cancels the pending job so the Room
     * write happens exactly once per visibility episode (see
     * [onVisibilityChanged]'s re-arm).
     *
     * Round 70 — this is LOCAL mark-read only now: the leave
     * receipt moved out to [maybeSendLeaveReadReceipt], sent
     * synchronously by [onVisibilityChanged] itself. The old
     * shape sent the receipt from the launched mark-read write —
     * which this early return skipped entirely once the episode
     * had already marked read, so a message that arrived while
     * the reader was viewing never got a receipt.
     */
    private fun markReadNow() {
        if (readMarked) return
        deferredMarkReadJob?.cancel()
        deferredMarkReadJob = null
        readMarked = true
        viewModelScope.launch {
            markRead.invoke(conversationId)
            refreshDisappearingSchedule()
        }
    }

    /**
     * Disappearing messages — re-arms the purge job after a
     * write that may have created a sooner expiry (a timer set
     * locally, an incoming message just read under a short
     * timer). Built from the context like the other
     * constructor-cap stores; a failure only means the sweep
     * runs at its previously armed time.
     */
    private suspend fun refreshDisappearingSchedule() {
        runCatching {
            com.relay.sms.system.scheduler.DisappearingMessagePurgeManager(
                context,
                repo,
            ).refreshSchedule()
        }
    }

    fun onVisibilityChanged(visible: Boolean) {
        if (visible) {
            threadVisible = true
            activeConversationTracker.setActive(conversationId)
            // Carrier-safe auto-recovery: opening a thread is a
            // natural moment to notice the cooldown expired or
            // a user text got through. The settings collector
            // restarts presence when Carrier-safe flips off.
            viewModelScope.launch {
                runCatching {
                    val recovery = com.relay.sms.system.carrier
                        .CarrierSafeRecovery(
                            settings,
                            carrierBlockStore,
                            runCatching { e2eEntryPoint().noticeStore() }
                                .getOrNull(),
                        )
                    // Evidence-based recovery first; then the
                    // stale-banner self-heal — Carrier-safe
                    // already off (manual or auto) must not
                    // leave the cooldown banner/pill behind
                    // while signals are flowing again.
                    if (!recovery.check()) {
                        recovery.reconcileCarrierSafeOff()
                    }
                }
            }
            // Round 67 — becoming visible starts the presence
            // signal (a no-op until the conversation hydrates and
            // the session is live — the conversation and peer-state
            // observers retry it when their gates open).
            startPresence()
            // Avatar self-heal — every visibility episode
            // re-asks for the peer profile(s), throttled per
            // peer in the probe manager. The open trigger ran
            // once per ViewModel, so returning to a thread
            // already in the back stack never repaired a
            // changed/lost profile. Hub mode only, like the
            // open probe: a linked device holds no identity.
            if (settings.state.value.mode != DeviceMode.CLIENT) {
                runCatching {
                    e2eEntryPoint().probeManager().onThreadVisible(conversationId)
                }.onFailure {
                    timber.log.Timber.w(it, "ThreadViewModel: profile refresh failed")
                }
            }
            // Round 62 (item 16) — re-arm the one-shot mark-read for
            // this visibility episode. A notification posted while the
            // thread was stopped (screen off, another app,
            // split-screen tap-away) was never cancelled: the relay
            // correctly posts while the thread is inactive, but
            // returning to the SAME thread instance neither re-ran
            // the deferred job (`readMarked` already true) nor marked
            // on leave ([markReadNow] no-ops on it too) — so the
            // notification sat in the shade even after the user read
            // the message and replied. Each return therefore gets
            // its own deferred mark-read, which cancels that
            // conversation's notifications ~600 ms after the thread
            // is visible again. The first open is unaffected:
            // `readMarked` starts false, so the window emission
            // schedules the job exactly as before — the re-arm only
            // fires on a return. Dropping the (finished) job
            // reference matters: without it [scheduleDeferredMarkRead]'s
            // `deferredMarkReadJob != null` guard would block the
            // re-schedule.
            if (readMarked) {
                readMarked = false
                deferredMarkReadJob = null
                scheduleDeferredMarkRead()
            }
        } else {
            threadVisible = false
            activeConversationTracker.clearActive(conversationId)
            // A refused typing START's retry dies on leave too
            // (it re-arms on the next keystroke after return),
            // and so does a live typing signal: leaving the
            // thread is not typing in it (2026-12-15 SMS-cap
            // audit — the heartbeat never checked visibility,
            // so a draft left behind heartbeated every 5 s
            // from the back stack / background).
            stopTyping()
            // Round 67 — leaving the thread stops the presence
            // signal (best effort: the receiver expires it after
            // 45 s without a heartbeat even if this send is
            // lost). Flap grace (2026-12-16): the STOP is held
            // 30 s, so a quick return keeps this episode
            // instead of paying STOP + VIEWING + fast beats.
            schedulePresenceStopGrace()
            // Feedback round 6 — leaving the thread marks it read at once
            // (see [markReadNow]): the deferred job may not have fired yet.
            markReadNow()
            // Round 70 — leaving the thread sends the leave receipt
            // (see [maybeSendLeaveReadReceipt]): one 0x07 receipt
            // covering everything read up to the leave, including a
            // message that arrived while the reader was already
            // viewing. Synchronous, and gated on something new
            // having arrived since the last receipt — so leaving
            // with nothing new sends nothing.
            maybeSendLeaveReadReceipt()
            bottomSeenThisEpisode = false
        }
    }

    fun onConversationOpened() {
        // Feedback round 6 — no mark-read here anymore: the first window
        // emission schedules the deferred one ([scheduleDeferredMarkRead]),
        // and leaving the thread marks read at once ([markReadNow]).
        // v1.3.3 bug #4 — auto-consume du partage entrant. Z3 audit fix : on ATTEND
        // que la conversation soit hydratée (state.conversation != null) avant
        // d'appeler onAttachmentPicked, qui sinon retourne early sans rien attacher
        // et le holder serait vidé pour rien.
        consumeIncomingShareIfAny()
    }

    /**
     * v1.4.0 (F5 forward feature) — stages the given [message] into [com.relay.sms.system.share
     * .IncomingShareHolder] so the next [ThreadViewModel] that hydrates (i.e. the
     * destination thread the user picks in [com.relay.sms.ui.components
     * .ForwardMessageSheet]) pulls it through [consumeIncomingShareIfAny] and pre-fills
     * its draft / staged attachment.
     *
     * The payload mirrors what the share-target flow produces for [android.content
     * .Intent.ACTION_SEND]:
     *   - `text` = the message body (trimmed, `null` if blank);
     *   - `uris` = the first attachment resolved by [resolveForwardMedia]: an HD
     *     chunk row stages the REASSEMBLED file (never one octet-stream part),
     *     an encrypted part stages decrypted plaintext, a plain part its URI.
     *   - `mimeType` = the resolved real MIME (drives the `AttachmentKind`
     *     selection in [onAttachmentPicked]). Suspend: reassembly/decrypt is IO;
     *     the caller awaits before navigating, like the note forward.
     */
    suspend fun stageForward(message: com.relay.sms.domain.model.Message) =
        stageForward(listOf(message))

    /**
     * Multi-select forward: every selected message stages —
     * bodies joined with a blank line (consecutive duplicate
     * captions, a carrier-split stack, collapse to one) and
     * every attachment resolved, in chronological order.
     */
    suspend fun stageForward(messages: List<com.relay.sms.domain.model.Message>) {
        val text = messages.map { it.body.trim() }
            .filter { it.isNotEmpty() }
            .fold(mutableListOf<String>()) { acc, body ->
                if (acc.lastOrNull() != body) acc.add(body)
                acc
            }
            .joinToString("\n\n")
            .takeIf { it.isNotBlank() }
        // Never stage a chunk part or ciphertext: resolveForwardMedia
        // reassembles HD transfers and decrypts ordinary encrypted
        // media, preserving the real name/MIME (video stays video).
        val resolver = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                E2eMediaResolverEntryPoint::class.java,
            ).mediaResolver()
        }.getOrNull()
        val payloads = messages.flatMap { message ->
            message.attachments.mapNotNull { attachment ->
                resolveForwardMedia(
                    context = context,
                    attachment = attachment,
                    threadMessages = _state.value.messages,
                    resolver = resolver,
                )
            }
        }
        val pending = com.relay.sms.system.share.IncomingShareHolder.Pending(
            uris = payloads.map { it.uri },
            mimeType = payloads.firstOrNull()?.mimeType
                ?: messages.firstNotNullOfOrNull {
                    it.attachments.firstOrNull()?.mimeType
                },
            text = text,
            // Round 56 — marque le transfert comme interne : le garde
            // d'AppRoot (SEC-03) ne doit pas l'effacer, voir
            // [com.relay.sms.ui.decideSharePendingAction].
            isForward = true,
        )
        if (!pending.isEmpty) {
            incomingShare.set(pending)
        }
    }

    /**
     * v1.3.3 bug #4 — auto-attach d'un partage entrant. Pas de routing dédié pour
     * v1.3.3 ; l'user choisit lui-même la conversation cible parmi sa liste après
     * tap sur Relay dans le chooser système. Le 1ᵉʳ URI du partage est attaché ;
     * les éventuels suivants (ACTION_SEND_MULTIPLE) sont ignorés cette release (v1.3.4
     * gérera le multi-attach). Le texte EXTRA_TEXT est préchargé dans le draft.
     *
     * Z3 audit fix : on suspend jusqu'à hydration de `state.conversation`. Sans ça
     * la course `onConversationOpened` ⇆ flow Room peut faire échouer silencieusement
     * `onAttachmentPicked` qui guarde `if (_state.value.conversation == null) return`.
     */
    private fun consumeIncomingShareIfAny() {
        viewModelScope.launch {
            // Attente bornée : si la conv n'arrive pas en 5 s (cas extrême purge
            // concurrente), on abandonne pour ne pas leaker le holder en RAM.
            val hydrated = withTimeoutOrNull(5_000L) {
                _state.first { it.conversation != null }
            }
            if (hydrated == null) {
                timber.log.Timber.w("consumeIncomingShareIfAny: conversation never hydrated, share ignored")
                return@launch
            }
            val pending = incomingShare.consume() ?: return@launch
            // 1) Texte → draft. Round 56 — ajouté au brouillon existant
            // au lieu d'être ignoré : un transfert vers une conversation
            // qui a déjà un brouillon ne faisait rien du tout.
            if (!pending.text.isNullOrBlank()) {
                val existing = _state.value.draft
                val merged = if (existing.isBlank()) {
                    pending.text
                } else {
                    "$existing\n${pending.text}"
                }
                // Merges without starting the typing signal (no
                // keystroke — see [updateDraftInternal]).
                updateDraftInternal(merged, notifyTyping = false)
            }
            // 2) Every URI → attachment via the standard
            // pipeline (multi-select forward and
            // ACTION_SEND_MULTIPLE alike). The kind reads each
            // URI's own type, falling back to the pending's.
            for (uri in pending.uris) {
                val mimeType = runCatching {
                    context.contentResolver.getType(uri)
                }.getOrNull() ?: pending.mimeType
                val kind = when {
                    mimeType?.startsWith("image/") == true ->
                        com.relay.sms.ui.components.AttachmentKind.PHOTO
                    mimeType?.startsWith("video/") == true ->
                        com.relay.sms.ui.components.AttachmentKind.VIDEO
                    mimeType == "text/x-vcard" || mimeType == "text/vcard" ->
                        com.relay.sms.ui.components.AttachmentKind.CONTACT
                    else -> com.relay.sms.ui.components.AttachmentKind.FILE
                }
                onAttachmentPicked(uri, kind)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        // v1.3.9 — libère le slot "conversation active" pour que les notifs futures
        // (l'app étant désormais en background ou sur une autre conv) repassent en
        // persistance normale. Le `compareAndSet` interne au tracker garantit qu'un
        // ViewModel d'une autre conv fraîchement init ne sera pas écrasé par ce clear
        // (race configChange : new init avant old onCleared).
        activeConversationTracker.clearActive(conversationId)
        recorderJob?.cancel()
        voiceRecorder.cancel()
        playbackController.stop()
        // Round 62 — leaving the thread stops the typing signal
        // (best effort: the receiver expires it after 20 s on SMS
        // without a heartbeat even if this send is lost; leaving
        // inside the start delay sends nothing at all).
        stopTyping()
        // Round 67 — leaving the thread stops the presence
        // signal too, held for the flap grace in the singleton
        // sender (2026-12-18): an immediate STOP here was why
        // a quick re-enter paid STOP + VIEWING.
        stopPresence(stopGrace = true)
        // Round 70 — backup for the leave receipt (see
        // [maybeSendLeaveReadReceipt]): the visibility callback
        // above is the primary path, but a ViewModel cleared
        // while still visible (navigation without ON_STOP) would
        // otherwise skip it. Best effort: the 1:1 send is
        // synchronous and lands; a group send launches in
        // [viewModelScope] and may be cancelled with the scope.
        // The dedup gate makes a second send after the visibility
        // path a no-op.
        maybeSendLeaveReadReceipt()
        // v1.2.3 audit F13: an attachment staged in `media_outgoing/` but never confirmed or
        // cancelled (Activity recreated, user backed out) leaks until the TelephonySyncWorker's
        // 24 h prune sweeps it. Clean up the in-memory staged file synchronously here so the
        // common path (rotate, back-out) never leaves a trail.
        // v1.3.4 — cleanup TOUS les fichiers cache des PJ stagées non-envoyées.
        _state.value.pendingAttachments.forEach { p -> runCatching { p.file.delete() } }
    }

    // Audit ARCH-M2 (v1.14.8) — Snackbars i18n : strings extraites en R.string FR+EN. Les
    // anciennes constantes `SNACK_*` (FR hardcodé) sont remplacées par ces helpers instance
    // qui résolvent via `context.getString`. Cohérent avec le reste de l'app (zéro hardcoded
    // hors comments / debug).
    private fun snackMaxDuration(): String = context.getString(
        com.relay.sms.R.string.snack_thread_max_duration,
        (VoiceRecorder.MAX_DURATION_MS / 1000).toInt(),
    )
    private fun snackAttachCopyFailed(): String = context.getString(
        com.relay.sms.R.string.snack_thread_attach_copy_failed,
    )

    /**
     * v1.28.13 (balayage des permissions refusées, MR F-Droid !38458) — l'échec d'une carte de
     * visite SANS `READ_CONTACTS` se dit comme tel. Le sélecteur accorde un accès temporaire à la
     * fiche choisie, mais la carte se lit à une autre adresse (`CONTENT_VCARD_URI`), que cet accès
     * ne couvre probablement pas. On n'interdit rien d'avance : on tente, et seul le message
     * d'échec change, pour que « Impossible de lire la pièce jointe » ne cache pas sa vraie cause.
     */
    private fun snackEchecPieceJointe(kind: com.relay.sms.ui.components.AttachmentKind): String {
        // Contacts-permission fix — the direct framework call, NOT
        // `ContextCompat.checkSelfPermission`: core 1.19's version
        // calls `TextUtils.equals` (then `Process.myPid`/`myUid`) on
        // its pre-33 path, and both are stubs that throw on plain-JVM
        // unit tests — the throw escaped inside `viewModelScope`
        // before the snackbar was emitted, so joining a contact
        // showed NO message at all (`ContactsRefusesTest` saw `[]`
        // for both cases). The framework call is API 23+ and minSdk
        // is 26, so on device this is exactly what ContextCompat does
        // for READ_CONTACTS. Same trap as
        // `RepositorySyncMessageSource.contactsReadiness`.
        val contactSansPermission = kind == com.relay.sms.ui.components.AttachmentKind.CONTACT &&
            context.checkSelfPermission(
                android.Manifest.permission.READ_CONTACTS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        return if (contactSansPermission) {
            context.getString(com.relay.sms.R.string.attach_contact_needs_permission)
        } else {
            snackAttachCopyFailed()
        }
    }
    private fun snackAttachCapReached(): String = context.getString(
        com.relay.sms.R.string.snack_thread_attach_cap_reached,
    )
    /**
     * An oversize sticker to a Relay peer: chunk the original bytes
     * across MMS messages (the pack-file transport, single-sticker
     * wire names) so the receiver reassembles one sticker, animation
     * preserved. Encrypted threads only — plain MMS keeps refusing,
     * and the guard re-checks here so no caller can chunk to a
     * non-Relay peer. Send cap: SINGLE_STICKER_SEND_MAX_CHUNKS chunks.
     */
    /**
     * Sends one HD photo/video as chunk MMS messages. Partial
     * failure keeps the pending attachment (retry starts a fresh
     * transfer; already-sent chunks are orphaned and render as a
     * waiting transfer on the other side — honest, not resumed).
     */
    private suspend fun dispatchChunkedMedia(
        pending: PendingAttachment,
        caption: String,
        revisionEnvoyee: Long,
        restageOnFailure: Boolean = false,
        // Minted by the caller when an instant bubble is showing,
        // so the tile can match this transfer's first chunk row;
        // the retry path (card already visible) mints its own.
        transferId: String =
            java.util.UUID.randomUUID().toString().replace("-", ""),
        optimisticSendId: Long? = null,
    ) {
        // The staged bar already cleared at send; a failure puts
        // the attachment back so the user can retry from it.
        fun restage() = restagePendingAttachment(pending, restageOnFailure)
        val conv = _state.value.conversation ?: run {
            finishOptimisticSend(optimisticSendId, success = false)
            restage()
            return
        }
        if (!isThreadEncryptedNow() || !cachedSettings.value.sending.effectiveChunkedHdSending) {
            finishOptimisticSend(optimisticSendId, success = false)
            restage()
            _events.tryEmit(Event.ShowSnackbar(snackAttachCapReached(), isError = true))
            return
        }
        // Carrier-safe never blocks media the user explicitly
        // sends. Only a FRESH notice arriving during dispatch
        // stops the remaining chunks (checked in the loop).
        val carrierNoticeAtStart = carrierBlockStore.lastNoticeAt()
        _state.update { it.copy(isSending = true) }
        var cancelledByUser = false
        var lowerQualityFailed = false
        var encryptRefused = false
        var carrierBlocked = false
        val ok = try {
            withContext(NonCancellable + io) {
                var ext = pending.displayName.substringAfterLast('.', "").lowercase()
                    .ifEmpty { if (pending.mimeType.startsWith("video/")) "mp4" else "jpg" }
                var sendFile = pending.file
                // Over-cap video: transcode down to the chunk cap
                // (the lower-quality note was shown at pick time).
                // Photos were already recompressed when staged.
                val capBytes = com.relay.sms.data.stickers.mediaChunkCapBytes(ext)
                val videoTargetBytes = if (pending.mimeType.startsWith("video/") && capBytes != null) {
                    com.relay.sms.media.VideoTranscoder.plannedTargetBytes(pending.file, capBytes)
                } else null
                if (videoTargetBytes != null) {
                    val transcoded = File(
                        context.cacheDir,
                        "media_chunk_send/transcoded-${System.currentTimeMillis()}.mp4",
                    ).apply { parentFile?.mkdirs() }
                    _state.update {
                        it.copy(
                            compressingVideo = CompressingVideo(
                                pending.file,
                                transferId = transferId,
                                baselineMaxMessageId = newestMessageId(it),
                            ),
                        )
                    }
                    val done = com.relay.sms.media.VideoTranscoder
                        .transcode(
                            pending.file,
                            transcoded,
                            videoTargetBytes,
                            shouldCancel = { hdCancelStore.isCancelled(transferId) },
                        ) { progress ->
                            _state.update { state ->
                                val current = state.compressingVideo
                                if (current?.file == pending.file) {
                                    state.copy(
                                        compressingVideo = current.copy(
                                            progress = progress,
                                        ),
                                    )
                                } else {
                                    state
                                }
                            }
                        }
                    if (done == null) {
                        if (hdCancelStore.isCancelled(transferId)) {
                            cancelledByUser = true
                            return@withContext false
                        }
                        // Routine compression is an optimization:
                        // failure under the cap sends the original.
                        if (capBytes != null && pending.file.length() > capBytes) {
                            lowerQualityFailed = true
                            return@withContext false
                        }
                    } else {
                        sendFile = done
                        ext = "mp4"
                    }
                }
                val bytes = runCatching { sendFile.readBytes() }.getOrNull()
                    ?: return@withContext false
                // One MMS first (Kristin 2026-12-19): when the
                // FINAL bytes (compressed photo / transcoded
                // video) plus caption fit the sending carrier's
                // MMS budget — the biggest size Android reports
                // for the carrier, within the conservative cap,
                // safe fallback when unreported — send a single
                // MMS instead of pieces. Only over that budget
                // does the chunked transfer below run. The send
                // requires encryption exactly like a chunk: it
                // was staged for an encrypted thread and must
                // never fall back to a plain MMS. No cancel
                // button rides this send (the optimistic tile
                // and the pending bubble show the loading bar
                // only); a cancel tapped during compression
                // still stops it before dispatch.
                val singleOutcome = tryDispatchSingleHdMms(
                    pending = pending,
                    caption = caption,
                    transferId = transferId,
                    sendFile = sendFile,
                    ext = ext,
                    bytes = bytes,
                    addresses = conv.addresses,
                    onCancelled = { cancelledByUser = true },
                    onEncryptRefused = { encryptRefused = true },
                )
                if (singleOutcome != null) return@withContext singleOutcome
                // Whole-file streaming (Kristin, 2026-12-31):
                // no chunks on direct. A streaming-eligible
                // 1:1 peer gets the file as ONE direct op
                // with smooth MB progress on the sending
                // tile; only a fallback restarts the chunked
                // transfer below (MMS chunking lives there).
                // Groups and client mode never reach it.
                val wholeOutcome = maybeDispatchWholeFileDirect(
                    pending = pending,
                    caption = caption,
                    transferId = transferId,
                    sendFile = sendFile,
                    ext = ext,
                    addresses = conv.addresses,
                    onCancelled = { cancelledByUser = true },
                )
                if (wholeOutcome != null) return@withContext wholeOutcome
                if (sendFile != pending.file) runCatching { sendFile.delete() }
                val chunks = com.relay.sms.data.stickers.splitMediaChunks(bytes, ext)
                    ?: return@withContext false
                // Sender preview copy: the sending card shows the
                // image at 50% under its bar, and the completed
                // stack reads this same cache file.
                runCatching {
                    val previewDir = File(context.cacheDir, "chunked_media")
                        .apply { mkdirs() }
                    // Atomic, never truncating in place: an
                    // external viewer reading this file must not
                    // see it change underneath (HD flash).
                    com.relay.sms.stickers.writeChunkedMediaAtomically(
                        File(previewDir, "$transferId.$ext"),
                        bytes,
                    )
                }
                // Sender retention: keep the source durably so a
                // peer's missing-chunk request (or a manual
                // retry) re-sends only the lost indices under
                // this transfer id.
                chunkRetainedStore.retain(
                    transferId = transferId,
                    kind = com.relay.sms.e2e.E2eChunkRequest.KIND_MEDIA,
                    extension = ext,
                    bytes = bytes,
                    addresses = conv.addresses.map { it.raw },
                    total = chunks.size,
                    conversationId = conversationId,
                )
                val dir = File(context.cacheDir, "media_chunk_send/$transferId")
                    .apply { mkdirs() }
                // Compression is done: the first chunk row (and
                // its HD sending card with the MB pill) takes
                // over from the compressing tile.
                _state.update { state ->
                    if (state.compressingVideo?.file == pending.file) {
                        state.copy(compressingVideo = null)
                    } else {
                        state
                    }
                }
                try {
                    for ((index, chunk) in chunks.withIndex()) {
                        // Cancelled from the sending card: the
                        // remaining chunks never go out.
                        if (hdCancelStore.isCancelled(transferId)) {
                            cancelledByUser = true
                            return@withContext false
                        }
                        // A fresh carrier notice arrived during
                        // this dispatch: stop the remaining
                        // chunks. A pre-existing episode does not
                        // stop a send the user explicitly started.
                        if (carrierBlockStore.lastNoticeAt() >
                            carrierNoticeAtStart
                        ) {
                            carrierBlocked = true
                            return@withContext false
                        }
                        // Cumulative chunk pacing (2026-12-11):
                        // the back-to-back MMS burst is what
                        // trips carrier blocking, and repeated
                        // small send/delete cycles accumulate —
                        // the pacer is process-wide, so this
                        // transfer shares one rate window with
                        // every other chunk dispatch.
                        val chunkPermit = com.relay.sms.system.carrier
                            .CarrierBlockStore.paceChunkSend()
                        // Recheck after the pacing wait: a cancel
                        // tapped during it must stop THIS chunk,
                        // not just the next one (2026-12-15).
                        if (hdCancelStore.isCancelled(transferId)) {
                            chunkPermit.release()
                            cancelledByUser = true
                            return@withContext false
                        }
                        val name = com.relay.sms.data.stickers.mediaChunkFileName(
                            transferId,
                            index + 1,
                            chunks.size,
                            ext,
                        )
                        val file = File(dir, name)
                        file.outputStream().use { it.write(chunk) }
                        val outcome = envoyer.invoke(
                            conv.addresses,
                            if (index == 0) caption else "",
                            attachments = listOf(
                                SendMediaMmsUseCase.AttachmentPayload(
                                    file = file,
                                    mimeType = "application/octet-stream",
                                    displayName = name,
                                ),
                            ),
                            conversationId = conversationId,
                        )
                        // Dynamic window: the slot refills when
                        // Android reports this chunk MMS finished.
                        when (outcome) {
                            is com.relay.sms.core.result.Outcome.Success ->
                                chunkPermit.bind(outcome.value.dispatched)
                            is com.relay.sms.core.result.Outcome.Failure ->
                                chunkPermit.release()
                        }
                        if (outcome is com.relay.sms.core.result.Outcome.Failure) {
                            encryptRefused = isChunkEncryptRefusal(outcome)
                            return@withContext false
                        }
                    }
                    true
                } finally {
                    runCatching { dir.deleteRecursively() }
                }
            }
        } finally {
            _state.update { state ->
                state.copy(
                    isSending = false,
                    compressingVideo = state.compressingVideo
                        ?.takeIf { it.file != pending.file },
                )
            }
        }
        if (!ok && cancelledByUser) {
            // Cancelled by the user: no re-stage, no error — the
            // card is already gone.
            _state.update {
                it.copy(pendingAttachments = it.pendingAttachments - pending)
            }
        } else if (ok) {
            _state.update {
                it.copy(pendingAttachments = it.pendingAttachments - pending)
            }
            effacerBrouillonSiIntact(revisionEnvoyee)
            clearTypingAfterSend()
        } else if (encryptRefused) {
            restage()
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.chunked_encrypt_failed),
                    isError = true,
                ),
            )
        } else if (carrierBlocked) {
            restage()
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.carrier_blocked_send_paused),
                    isError = true,
                ),
            )
        } else if (lowerQualityFailed) {
            restage()
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.media_lower_quality_failed),
                    isError = true,
                ),
            )
        } else {
            restage()
            _events.tryEmit(Event.ShowSnackbar(snackAttachCapReached(), isError = true))
        }
        finishOptimisticSend(optimisticSendId, ok)
    }

    /**
     * One MMS first (Kristin 2026-12-19): when the FINAL bytes
     * (compressed photo / transcoded video) plus caption fit
     * the sending carrier's MMS budget — the biggest size
     * Android reports for the carrier, within the conservative
     * cap, safe fallback when unreported — send a single MMS
     * instead of pieces. Only over that budget does the
     * chunked transfer run. The send requires encryption
     * exactly like a chunk: it was staged for an encrypted
     * thread and must never fall back to a plain MMS. No
     * cancel button rides this send (the optimistic tile and
     * the pending bubble show the loading bar only); a cancel
     * tapped during compression still stops it before
     * dispatch. Null when the single-MMS path does not apply.
     */
    @Suppress("LongParameterList")
    private suspend fun tryDispatchSingleHdMms(
        pending: PendingAttachment,
        caption: String,
        transferId: String,
        sendFile: File,
        ext: String,
        bytes: ByteArray,
        addresses: List<com.relay.sms.domain.model.PhoneAddress>,
        onCancelled: () -> Unit,
        onEncryptRefused: () -> Unit,
    ): Boolean? {
        if (_state.value.isClientMode ||
            !com.relay.sms.data.stickers.hdMediaFitsSingleMms(
                sizeBytes = bytes.size.toLong(),
                captionBytes = caption.toByteArray(Charsets.UTF_8).size.toLong(),
                payloadBudgetBytes = carrierPayloadCapBytes(),
            )
        ) {
            return null
        }
        if (hdCancelStore.isCancelled(transferId)) {
            onCancelled()
            if (sendFile != pending.file) runCatching { sendFile.delete() }
            return false
        }
        _state.update { state ->
            if (state.compressingVideo?.file == pending.file) {
                state.copy(compressingVideo = null)
            } else {
                state
            }
        }
        val singleName = pending.displayName
            .substringBeforeLast('.', pending.displayName) + "." + ext
        val singleFile = if (sendFile == pending.file) {
            pending.file
        } else {
            File(
                File(context.cacheDir, "media_chunk_send/$transferId")
                    .apply { mkdirs() },
                singleName,
            ).apply { writeBytes(bytes) }
        }
        val outcome = envoyer.invoke(
            addresses,
            caption,
            attachments = listOf(
                SendMediaMmsUseCase.AttachmentPayload(
                    file = singleFile,
                    mimeType = pending.mimeType,
                    displayName = singleName,
                ),
            ),
            conversationId = conversationId,
            requireEncrypted = true,
        )
        if (sendFile != pending.file) {
            runCatching { sendFile.delete() }
            runCatching { singleFile.delete() }
        }
        ThreadOpenDiagnostics(context).append(
            "media-send single-mms bytes=${bytes.size} dispatch=" +
                if (outcome is com.relay.sms.core.result.Outcome.Success) {
                    "handed-off"
                } else {
                    "failed"
                },
        )
        if (outcome is com.relay.sms.core.result.Outcome.Failure) {
            if (isChunkEncryptRefusal(outcome)) onEncryptRefused()
            return false
        }
        return true
    }

    /**
     * Whole-file direct stream attempt for [dispatchChunkedMedia]:
     * true when delivered, false when cancelled (dispatch
     * nothing), null to fall through to the chunked transfer
     * (not streaming-eligible, or direct died and the gate's
     * one >50% retry already ran). The sending tile shows
     * smooth MB progress and the cancel X for the stream's
     * duration; the mirror row lands only on the peer ack.
     */
    /** Gate for [tryDispatchWholeFileDirect]: 1:1 hub sends only. */
    @Suppress("LongParameterList")
    private suspend fun maybeDispatchWholeFileDirect(
        pending: PendingAttachment,
        caption: String,
        transferId: String,
        sendFile: File,
        ext: String,
        addresses: List<com.relay.sms.domain.model.PhoneAddress>,
        onCancelled: () -> Unit,
    ): Boolean? {
        if (addresses.size != 1 ||
            _state.value.isClientMode ||
            hdCancelStore.isCancelled(transferId)
        ) {
            return null
        }
        val outcome = tryDispatchWholeFileDirect(
            pending = pending,
            caption = caption,
            transferId = transferId,
            sendFile = sendFile,
            ext = ext,
            address = addresses.single().raw,
            onCancelled = onCancelled,
        )
        if (outcome != null && sendFile != pending.file) {
            runCatching { sendFile.delete() }
        }
        return outcome
    }

    @Suppress("LongParameterList")
    private suspend fun tryDispatchWholeFileDirect(
        pending: PendingAttachment,
        caption: String,
        transferId: String,
        sendFile: File,
        ext: String,
        address: String,
        onCancelled: () -> Unit,
    ): Boolean? {
        val sender = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.direct.DirectExtrasEntryPoint::class.java,
            ).wholeFileDirectSender()
        }.getOrNull() ?: return null
        val totalBytes = sendFile.length()
        _state.update {
            it.copy(
                compressingVideo = CompressingVideo(
                    pending.file,
                    progress = 0f,
                    transferId = transferId,
                    streamTotalBytes = totalBytes,
                    streamIsVideo = pending.mimeType
                        .startsWith("video/"),
                    // Keep the compression tile's baseline when
                    // the stream replaces it: the real row is
                    // still newer than everything at tile start.
                    baselineMaxMessageId = it.compressingVideo
                        ?.baselineMaxMessageId ?: newestMessageId(it),
                ),
            )
        }
        try {
            val displayName = pending.displayName
                .substringBeforeLast('.', pending.displayName) + "." + ext
            return when (
                sender.trySend(
                    address = address,
                    transferId = transferId,
                    file = sendFile,
                    mimeType = pending.mimeType,
                    displayName = displayName,
                    caption = caption,
                    subId = null,
                    onProgress = { sent, total ->
                        _state.update { state ->
                            val current = state.compressingVideo
                            if (current?.transferId == transferId &&
                                current.streamTotalBytes != null
                            ) {
                                state.copy(
                                    compressingVideo = current.copy(
                                        progress = if (total > 0L) {
                                            sent.toFloat() / total
                                        } else {
                                            0f
                                        },
                                    ),
                                )
                            } else {
                                state
                            }
                        }
                    },
                )
            ) {
                com.relay.sms.direct.WholeFileDirectSender.Result.DELIVERED ->
                    true
                com.relay.sms.direct.WholeFileDirectSender.Result.CANCELLED -> {
                    onCancelled()
                    false
                }
                com.relay.sms.direct.WholeFileDirectSender.Result.FALLBACK ->
                    null
            }
        } finally {
            _state.update { state ->
                if (state.compressingVideo?.transferId == transferId &&
                    state.compressingVideo?.streamTotalBytes != null
                ) {
                    state.copy(compressingVideo = null)
                } else {
                    state
                }
            }
        }
    }

    private fun restagePendingAttachment(pending: PendingAttachment, restageOnFailure: Boolean) {
        if (!restageOnFailure) return
        _state.update {
            if (pending in it.pendingAttachments) {
                it
            } else {
                it.copy(pendingAttachments = it.pendingAttachments + pending)
            }
        }
    }

    private fun isThreadEncryptedNow(): Boolean =
        _state.value.e2ePeerState == E2ePeerState.ENCRYPTED ||
            _state.value.e2eGroupState == GroupEncryptionState.Encrypted

    fun sendChunkedSticker(packId: String, itemFile: String) {
        if (vaultMessageBlocked()) return
        // Confirm-before-send gates the chunked sticker too —
        // it used to bypass the setting ordinary stickers obeyed.
        if (cachedSettings.value.sending.confirmBeforeBroadcast) {
            pendingStickerConfirm = { dispatchChunkedSticker(packId, itemFile) }
            _state.update {
                it.copy(pendingAttachmentSend = true, pendingStickerSend = true)
            }
            return
        }
        dispatchChunkedSticker(packId, itemFile)
    }

    private fun dispatchChunkedSticker(packId: String, itemFile: String) {
        val conv = _state.value.conversation ?: return
        val encrypted = _state.value.e2ePeerState ==
            com.relay.sms.data.local.db.entity.E2ePeerState.ENCRYPTED ||
            _state.value.e2eGroupState ==
            com.relay.sms.e2e.GroupEncryptionState.Encrypted
        if (!cachedSettings.value.sending.effectiveChunkedHdSending) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.chunked_hd_off),
                    isError = true,
                ),
            )
            return
        }
        // Carrier-safe does not block a sticker the user
        // explicitly sends; only a fresh notice mid-dispatch
        // stops remaining chunks (loop below).
        if (!encrypted) {
            _events.tryEmit(
                Event.ShowSnackbar(snackStickerTooLarge(), isError = true),
            )
            return
        }
        // Over the send cap (~3.5 MB): refused even Relay-to-Relay,
        // with its own message — no invite pitch, they have Relay.
        val stickerBytes = com.relay.sms.data.stickers.StickerPackFiles
            .stickerFile(context, packId, itemFile).length()
        if (stickerBytes > com.relay.sms.data.stickers.SINGLE_STICKER_SEND_MAX_CHUNKS *
            com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
        ) {
            _events.tryEmit(
                Event.ShowSnackbar(
                    context.getString(com.relay.sms.R.string.sticker_over_parts_cap),
                    isError = true,
                ),
            )
            return
        }
        // Instant bubble in the tap, like the ordinary sticker:
        // read / split / preview / retention all ran before the
        // first chunk row landed.
        val transferId = java.util.UUID.randomUUID().toString().replace("-", "")
        val optimisticId = addOptimisticSend(
            previewFile = com.relay.sms.data.stickers.StickerPackFiles
                .stickerFile(context, packId, itemFile),
            mimeType = "image/webp",
            isSticker = true,
            isChunkedSticker = true,
            matchNames = setOf(transferId),
            matchByToken = true,
        )
        viewModelScope.launch {
            var encryptRefused = false
            var carrierBlocked = false
            val carrierNoticeAtStart = carrierBlockStore.lastNoticeAt()
            var dispatchedTransferId: String? = null
            val ok = withContext(io) {
                val source = com.relay.sms.data.stickers.StickerPackFiles
                    .stickerFile(context, packId, itemFile)
                val bytes = runCatching { source.readBytes() }.getOrNull()
                    ?: return@withContext false
                val chunks = com.relay.sms.data.stickers.splitSingleSticker(bytes)
                    ?: return@withContext false
                val extension = itemFile.substringAfterLast('.', "").lowercase()
                if (extension !in setOf("webp", "png", "tgs", "jpg", "jpeg", "gif")) return@withContext false
                dispatchedTransferId = transferId
                runCatching {
                    val previewDir = File(context.cacheDir, "chunked_media")
                        .apply { mkdirs() }
                    com.relay.sms.stickers.writeChunkedMediaAtomically(
                        File(previewDir, "$transferId.$extension"),
                        bytes,
                    )
                }
                // Sender retention, like chunked HD media: a
                // missing-chunk request / manual retry re-sends
                // only the lost indices under this transfer id.
                chunkRetainedStore.retain(
                    transferId = transferId,
                    kind = com.relay.sms.e2e.E2eChunkRequest.KIND_STICKER,
                    extension = extension,
                    bytes = bytes,
                    addresses = conv.addresses.map { it.raw },
                    total = chunks.size,
                    conversationId = conversationId,
                )
                val dir = File(context.cacheDir, "sticker_chunk_send/$transferId")
                    .apply { mkdirs() }
                try {
                    for ((index, chunk) in chunks.withIndex()) {
                        if (hdCancelStore.isCancelled(transferId)) {
                            return@withContext false
                        }
                        // Fresh notice mid-dispatch: stop the
                        // remaining chunks.
                        if (carrierBlockStore.lastNoticeAt() >
                            carrierNoticeAtStart
                        ) {
                            carrierBlocked = true
                            return@withContext false
                        }
                        // Cumulative chunk pacing, like HD media.
                        val chunkPermit = com.relay.sms.system.carrier
                            .CarrierBlockStore.paceChunkSend()
                        if (hdCancelStore.isCancelled(transferId)) {
                            chunkPermit.release()
                            return@withContext false
                        }
                        val name = com.relay.sms.data.stickers.singleStickerChunkFileName(
                            transferId,
                            index + 1,
                            chunks.size,
                            extension,
                        )
                        val file = File(dir, name)
                        file.outputStream().use { it.write(chunk) }
                        val outcome = envoyer.invoke(
                            conv.addresses,
                            "",
                            attachments = listOf(
                                SendMediaMmsUseCase.AttachmentPayload(
                                    file = file,
                                    mimeType = "application/octet-stream",
                                    displayName = name,
                                ),
                            ),
                            conversationId = conversationId,
                        )
                        when (outcome) {
                            is com.relay.sms.core.result.Outcome.Success ->
                                chunkPermit.bind(outcome.value.dispatched)
                            is com.relay.sms.core.result.Outcome.Failure ->
                                chunkPermit.release()
                        }
                        if (outcome is com.relay.sms.core.result.Outcome.Failure) {
                            encryptRefused = isChunkEncryptRefusal(outcome)
                            return@withContext false
                        }
                    }
                    true
                } finally {
                    runCatching { dir.deleteRecursively() }
                }
            }
            val cancelled = dispatchedTransferId
                ?.let { hdCancelStore.isCancelled(it) } == true
            if (!ok && !cancelled) {
                val message = when {
                    encryptRefused ->
                        context.getString(com.relay.sms.R.string.chunked_encrypt_failed)
                    carrierBlocked ->
                        context.getString(com.relay.sms.R.string.carrier_blocked_send_paused)
                    else -> snackStickerTooLarge()
                }
                _events.tryEmit(Event.ShowSnackbar(message, isError = true))
            }
            finishOptimisticSend(optimisticId, ok)
        }
    }

    /**
     * Kristin 2026-12-08 — cancels in-flight chunked transfers
     * (one card, or every incomplete member of a grouped card).
     * The tombstone lands first, so a dispatch loop already
     * running stops before its next chunk and recovery never
     * revives the transfer; then the rows delete whole (linked
     * devices follow), the retained source drops, and the peer
     * is told to stop their side too. Client mode routes the
     * whole thing to the hub, which does the same there; the
     * local tombstone hides the card here meanwhile.
     */
    fun cancelCompressingVideo(transferId: String) { hdCancelStore.cancel(transferId) }

    /** Newest message id in [state], the compressing tile's baseline. */
    private fun newestMessageId(state: UiState): Long =
        state.messages.maxOfOrNull { it.id } ?: 0L

    /**
     * Receiver cancel of an incoming direct stream (Kristin,
     * 2026-12-31): transfer-cancel packet on the established
     * channel (zero SMS, sender stops, no MMS fallback),
     * local partial + temp dropped, tile retired at once.
     */
    fun cancelIncomingDirectStream(transferId: String) {
        val address = _state.value.conversation
            ?.takeIf { !it.isGroup && it.addresses.size == 1 }
            ?.addresses?.firstOrNull()?.raw ?: return
        hdCancelStore.cancel(transferId)
        directExtrasManagerOrNull()
            ?.sendDirectTransferCancel(address, transferId)
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.direct.DirectExtrasEntryPoint::class.java,
            ).directMediaReceiver().cancelStream(
                address.canonicalPhone(),
                transferId,
            )
        }
        _state.update { state ->
            state.copy(
                incomingDirectStreams = state.incomingDirectStreams
                    .filterNot {
                        it.transferId.equals(
                            transferId,
                            ignoreCase = true,
                        )
                    },
            )
        }
    }

    fun cancelChunkedTransfers(
        requests: List<com.relay.sms.stickers.ChunkedTransferCancelRequest>,
    ) {
        if (requests.isEmpty()) return
        viewModelScope.launch {
            requests.forEach { hdCancelStore.cancel(it.transferId) }
            if (_state.value.isClientMode) {
                val sender = clientActionSenderOrNull()
                var failed = sender == null
                if (sender != null) {
                    for (request in requests) {
                        val outcome = sender.cancelChunkTransfer(
                            conversationId,
                            request.transferId,
                            if (request.incoming) {
                                SyncProtocol.ChunkedTransferCancel
                                    .DIRECTION_INCOMING
                            } else {
                                SyncProtocol.ChunkedTransferCancel
                                    .DIRECTION_OUTGOING
                            },
                        )
                        if (outcome is Outcome.Failure) failed = true
                    }
                }
                if (failed) showDeleteFailed()
                return@launch
            }
            val erased = repo.deleteMessages(
                requests.map { it.leaderMessageId },
                requests.map { it.transferId }.toSet(),
            )
            mutationEntryPointOrNull()?.mutationForwarder()
                ?.onMessagesDeleted(erased.map { it to conversationId })
            requests.forEach { chunkRetainedStore.delete(it.transferId) }
            notifyChunkCancel(requests)
        }
    }

    /** Tells the peer(s) to stop their side of cancelled transfers. */
    private suspend fun notifyChunkCancel(
        requests: List<com.relay.sms.stickers.ChunkedTransferCancelRequest>,
    ) {
        val manager = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.sync.ChunkRecoveryEntryPoint::class.java,
            ).chunkRecoveryManager()
        }.getOrNull() ?: return
        val convAddresses = _state.value.conversation?.addresses
            ?.map { it.raw }.orEmpty()
        for (request in requests) {
            // Incoming: only the sender needs telling. Outgoing:
            // every recipient (a group member each).
            val addresses = if (request.incoming) {
                listOfNotNull(
                    _state.value.messages
                        .firstOrNull { it.id == request.leaderMessageId }
                        ?.address,
                )
            } else {
                convAddresses
            }
            // Kristin 2026-12-31 — an incoming cancel rides the
            // established direct channel when there is one
            // (zero SMS, sender stops promptly); the SMS
            // chunk-cancel is only for no-channel / old peers.
            val directManager = directExtrasManagerOrNull()
            val remaining = if (request.incoming && directManager != null) {
                addresses.filter { address ->
                    !directManager.sendDirectTransferCancel(
                        address,
                        request.transferId,
                    )
                }
            } else {
                addresses
            }
            if (remaining.isEmpty()) continue
            manager.sendChunkCancel(
                addresses = remaining,
                tid = request.transferId,
                kind = if (request.isSticker) {
                    com.relay.sms.e2e.E2eChunkRequestMessage.KIND_STICKER
                } else {
                    com.relay.sms.e2e.E2eChunkRequestMessage.KIND_MEDIA
                },
                ext = request.extension,
                total = request.total,
            )
        }
    }

    /**
     * Retries a failed/stalled chunked transfer. With a retained
     * source copy, re-sends only the indices whose latest chunk
     * row FAILED or was never dispatched, under the SAME
     * transfer id (a pure stall — every row sent, chunks lost
     * in transit — re-sends every index; the receiver dedupes
     * per index). Without retention (a transfer sent before it
     * existed), falls back to the sender preview copy
     * (`chunked_media/<transferId>.<ext>`) as a fresh transfer.
     * Neither copy (synced device / cache cleared / retention
     * expired) means an honest failure message instead of a
     * silent no-op.
     */
    fun retryChunkedTransfer(transferId: String, extension: String, isSticker: Boolean) {
        val conv = _state.value.conversation ?: return
        // A manual retry is user-initiated: Carrier-safe does
        // not block it. Only a fresh notice during the retry
        // stops remaining chunks.
        val preview = File(context.cacheDir, "chunked_media/$transferId.$extension")
        viewModelScope.launch {
            val retained = withContext(io) { chunkRetainedStore.get(transferId) }
                ?.takeIf {
                    it.extension.equals(extension, ignoreCase = true) &&
                        (it.kind == com.relay.sms.e2e.E2eChunkRequest.KIND_STICKER) ==
                        isSticker
                }
            if (retained != null) {
                val indices = chunkIndicesToResend(
                    transferId,
                    retained.total,
                    isSticker,
                )
                val carrierNoticeAtRetryStart =
                    carrierBlockStore.lastNoticeAt()
                val ok = withContext(io) {
                    com.relay.sms.e2e.resendRetainedChunks(
                        envoyer = envoyer,
                        cacheDir = context.cacheDir,
                        retained = retained,
                        indices = indices,
                        conversationId = conversationId,
                        isCancelled = { hdCancelStore.isCancelled(it) },
                        isCarrierBlocked = {
                            carrierBlockStore.lastNoticeAt() >
                                carrierNoticeAtRetryStart
                        },
                    )
                }
                if (!ok) {
                    _events.tryEmit(
                        Event.ShowSnackbar(
                            context.getString(
                                com.relay.sms.R.string.transfer_send_failed,
                            ),
                            isError = true,
                        ),
                    )
                }
                return@launch
            }
            if (!preview.exists()) {
                _events.tryEmit(
                    Event.ShowSnackbar(
                        context.getString(
                            com.relay.sms.R.string.media_lower_quality_failed,
                        ),
                        isError = true,
                    ),
                )
                return@launch
            }
            if (!isSticker) {
                dispatchChunkedMedia(
                    PendingAttachment(
                        file = preview,
                        mimeType = if (
                            extension in com.relay.sms.data.stickers.VIDEO_EXTENSIONS
                        ) {
                            "video/mp4"
                        } else {
                            "image/jpeg"
                        },
                        displayName = preview.name,
                        sizeBytes = preview.length(),
                        chunkedMedia = true,
                    ),
                    caption = "",
                    revisionEnvoyee = -1L,
                )
                return@launch
            }
            var encryptRefused = false
            val ok = withContext(io) {
                val bytes = runCatching { preview.readBytes() }.getOrNull()
                    ?: return@withContext false
                val chunks = com.relay.sms.data.stickers.splitSingleSticker(bytes)
                    ?: return@withContext false
                val newTransferId = java.util.UUID.randomUUID().toString().replace("-", "")
                runCatching {
                    com.relay.sms.stickers.writeChunkedMediaAtomically(
                        File(
                            context.cacheDir,
                            "chunked_media/$newTransferId.$extension",
                        ),
                        bytes,
                    )
                }
                // The fresh transfer retains its source too, so
                // ITS retry can stay on the same transfer id.
                chunkRetainedStore.retain(
                    transferId = newTransferId,
                    kind = com.relay.sms.e2e.E2eChunkRequest.KIND_STICKER,
                    extension = extension,
                    bytes = bytes,
                    addresses = conv.addresses.map { it.raw },
                    total = chunks.size,
                    conversationId = conversationId,
                )
                val dir = File(context.cacheDir, "sticker_chunk_send/$newTransferId")
                    .apply { mkdirs() }
                try {
                    for ((index, chunk) in chunks.withIndex()) {
                        if (hdCancelStore.isCancelled(newTransferId)) {
                            return@withContext false
                        }
                        // Same dynamic chunk window as every
                        // other dispatch loop (this retry path
                        // previously had no pacing at all).
                        val chunkPermit = com.relay.sms.system.carrier
                            .CarrierBlockStore.paceChunkSend()
                        if (hdCancelStore.isCancelled(newTransferId)) {
                            chunkPermit.release()
                            return@withContext false
                        }
                        val name = com.relay.sms.data.stickers.singleStickerChunkFileName(
                            newTransferId,
                            index + 1,
                            chunks.size,
                            extension,
                        )
                        val file = File(dir, name)
                        file.outputStream().use { it.write(chunk) }
                        val outcome = envoyer.invoke(
                            conv.addresses,
                            "",
                            attachments = listOf(
                                SendMediaMmsUseCase.AttachmentPayload(
                                    file = file,
                                    mimeType = "application/octet-stream",
                                    displayName = name,
                                ),
                            ),
                            conversationId = conversationId,
                        )
                        when (outcome) {
                            is com.relay.sms.core.result.Outcome.Success ->
                                chunkPermit.bind(outcome.value.dispatched)
                            is com.relay.sms.core.result.Outcome.Failure ->
                                chunkPermit.release()
                        }
                        if (outcome is com.relay.sms.core.result.Outcome.Failure) {
                            encryptRefused = isChunkEncryptRefusal(outcome)
                            return@withContext false
                        }
                    }
                    true
                } finally {
                    runCatching { dir.deleteRecursively() }
                }
            }
            if (!ok) {
                val message = if (encryptRefused) {
                    context.getString(com.relay.sms.R.string.chunked_encrypt_failed)
                } else {
                    snackStickerTooLarge()
                }
                _events.tryEmit(Event.ShowSnackbar(message, isError = true))
            }
        }
    }

    /**
     * Details → Invite on a non-encrypted group: stage the
     * invite in the composer for editing instead of sending it.
     * Any existing draft is kept above the invite. Programmatic
     * set, so no typing signal starts until a real keystroke.
     */
    fun stageGroupInviteInComposer() {
        val conv = _state.value.conversation ?: return
        if (!conv.isGroup || conv.groupLeftAt != null || conv.groupBlockedAt != null) return
        val staged = com.relay.sms.invite.InviteFriends
            .appendGroupInviteToDraft(_state.value.draft)
        if (staged != _state.value.draft) {
            updateDraftInternal(staged, notifyTyping = false)
        }
    }

    fun leaveGroup(onResult: (Boolean) -> Unit) {
        val conv = _state.value.conversation
        if (conv == null || !conv.isGroup) {
            onResult(false)
            return
        }
        val encrypted = _state.value.e2eGroupState == GroupEncryptionState.Encrypted
        viewModelScope.launch {
            val ok = if (_state.value.isClientMode) {
                val action = if (encrypted) {
                    com.relay.sms.domain.clientmode.ClientAction.LeaveGroup(conversationId)
                } else {
                    com.relay.sms.domain.clientmode.ClientAction.LeavePlainGroup(conversationId)
                }
                clientActionSenderOrNull()?.sendAction(action) == true
            } else {
                val manager = mutationEntryPointOrNull()?.groupLeaveManager()
                if (manager == null) {
                    false
                } else if (encrypted) {
                    manager.leaveEncrypted(conversationId)
                } else {
                    manager.leavePlain(conversationId)
                }
            }
            onResult(ok)
        }
    }

    /** The Relay invite, sent as a plain message in this thread. */
    fun sendRelayInvite() {
        val conv = _state.value.conversation ?: return
        viewModelScope.launch {
            withContext(io) {
                envoyer.invoke(
                    conv.addresses,
                    com.relay.sms.invite.InviteFriends.MESSAGE,
                    conversationId = conversationId,
                )
            }
        }
    }

    /**
     * Indices of transfer [transferId] a same-transfer retry
     * must re-send: every index whose LATEST chunk row in the
     * loaded thread (oldest first, so later rows overwrite) is
     * FAILED, plus indices with no row at all (the dispatch
     * loop stopped before them). None needed means every row
     * went out — a stall/loss retry re-sends all indices.
     */
    private fun chunkIndicesToResend(
        transferId: String,
        total: Int,
        isSticker: Boolean,
    ): List<Int> {
        val latestStatusByIndex = mutableMapOf<Int, Message.Status>()
        for (message in _state.value.messages) {
            if (message.isIncoming) continue
            for (attachment in message.attachments) {
                val index = if (isSticker) {
                    com.relay.sms.data.stickers
                        .parseSingleStickerChunk(attachment.fileName)
                        ?.takeIf { it.transferId == transferId }?.index
                } else {
                    com.relay.sms.data.stickers
                        .parseMediaChunk(attachment.fileName)
                        ?.takeIf { it.transferId == transferId }?.index
                }
                if (index != null) latestStatusByIndex[index] = message.status
            }
        }
        val needed = (1..total).filter {
            latestStatusByIndex[it] == null ||
                latestStatusByIndex[it] == Message.Status.FAILED
        }
        return needed.ifEmpty { (1..total).toList() }
    }

    private fun snackStickerTooLarge(): String = context.getString(com.relay.sms.R.string.sticker_too_large)

    /**
     * True when a chunk send refused because it could not go out
     * encrypted (never plain) — the user sees the encrypt-failed
     * message and can retry, instead of a misleading size error.
     */
    private fun isChunkEncryptRefusal(
        outcome: com.relay.sms.core.result.Outcome.Failure,
    ): Boolean {
        val error = outcome.error as? AppError.Validation
        return error?.message == com.relay.sms.domain.mms.CHUNK_ENCRYPTION_REFUSED
    }
    private fun snackVoiceTooLarge(): String = context.getString(com.relay.sms.R.string.snack_thread_voice_too_large)
    private fun snackVoiceSent(): String = context.getString(com.relay.sms.R.string.snack_thread_voice_sent)
    private fun snackNumbersBlocked(): String = context.getString(com.relay.sms.R.string.snack_thread_numbers_blocked)

    private fun snackBlockFailed(): String = context.getString(com.relay.sms.R.string.snack_block_failed)

    private fun snackBlockPartial(blocked: Int, total: Int): String =
        context.getString(com.relay.sms.R.string.snack_block_partial, blocked, total)

    private companion object {
        /**
         * Messages loaded per page. 200 comfortably fills any screen, so the first paint looks
         * complete, while keeping the per-emission cost flat on very long threads: before v1.24.0
         * every incoming SMS re-read and re-mapped the entire conversation.
         */
        const val PAGE_SIZE: Int = 200

        /**
         * Messages loaded on first open. The first paint must compose and lay out the whole
         * window before the list is shown — so a 200-message first window is what makes
         * opening a long conversation feel slow. 50 still fills several screens of history,
         * and the "load older" row pages the rest in 200-message steps via [PAGE_SIZE].
         * (Round 43 — the reversed list starts at the bottom by layout, so there is no
         * first-paint jump anymore; the window size is still about compose cost.)
         */
        const val INITIAL_WINDOW_SIZE: Int = 50

        /**
         * Feedback round 6 — debounce on the thread search query, mirroring the
         * conversations-list search (`debounce(200ms)`): one Room query per
         * pause in typing instead of one per keystroke.
         */
        const val THREAD_SEARCH_DEBOUNCE_MS: Long = 200L

        /**
         * Contact-name live refresh — quiet period after a
         * provider change before the header photo and the cached
         * group sender names re-resolve. The `MainApplication`
         * observer already debounces the Room refresh; this only
         * coalesces the in-memory re-resolution when several
         * change notifications land together.
         */
        const val CONTACT_CHANGE_DEBOUNCE_MS: Long = 300L

        /**
         * Feedback round 6 — delay before marking the conversation read after
         * the first window lands. The thread opens under a 300 ms slide while
         * the first paint composes and jumps to the bottom; marking read
         * immediately writes to Room, which re-emits the window and recomposes
         * the whole visible list a second time — still inside the animation.
         * 600 ms lands safely past the slide and the first scroll, so the
         * re-emission hits a settled list.
         */
        const val MARK_READ_DELAY_MS: Long = 600L

        // Audit C3 (v1.14.8) — Alias local pointant vers la SOURCE UNIQUE [MmsConstants].
        // Avant : `280L * 1024L` dupliqué ici ET dans `VoiceRecorder.MAX_SIZE_BYTES`.
        const val CARRIER_PAYLOAD_CAP_BYTES: Long = com.relay.sms.core.mms.MmsConstants.CARRIER_PAYLOAD_CAP_BYTES

        // The picker copy ceiling lives in [LargeAttachmentPolicy]:
        // over 64 MB warns (Kristin 2026-12-08), over 512 MB refuses.

        private const val COPIE_TAMPON_BYTES = 64 * 1024

        /** Bound for a successful tile whose row match never lands. */
        private const val OPTIMISTIC_SEND_LINGER_MS = 4_000L

        /** Landed-row anchor keys kept (newest sends). */
        private const val LANDED_OPTIMISTIC_KEY_LIMIT = 32

        /**
         * X2 audit v1.3.1 — fenêtre de dédup pour les envois SMS de réaction. Un user qui
         * tape/retire/re-tape rapidement le même emoji ne paie qu'un SMS dans cette fenêtre.
         * 60 secondes est large : couvre la rafale émotionnelle typique sans bloquer un
         * envoi légitime "j'ai re-réfléchi 2 min plus tard".
         */
        const val REACTION_DEDUP_WINDOW_MS: Long = 60_000L

        /**
         * The typing idle stop: STOP 5 s after the last
         * keystroke (the desktop's rule), every mode since
         * 2026-12-15. Start delay and heartbeat cadence are the
         * transport's ([TypingIndicatorPolicy.timingFor]) — SMS
         * 1.8 s / 10 s, direct immediate / 5 s — in hub and
         * client mode alike, since client typing reaches the
         * peer as an SMS the hub forwards.
         */
        const val TYPING_IDLE_STOP_MS: Long = 5_000L

        /**
         * Gate-restart (2026-12-14) — presence retry after a
         * transient send failure (slower than the 20 s
         * heartbeat: nothing is out yet, so there is no
         * active window to keep alive), plus the slack past
         * the carrier cooldown's end so the retry never
         * races the gate it is waiting on.
         */
        const val PRESENCE_RETRY_MS: Long = 30_000L
        const val PRESENCE_RETRY_SLACK_MS: Long = 1_000L
    }
}

/**
 * Feedback round 5 — the message a search jump anchored the window on: its id
 * plus its date, the keyset anchor of the window query.
 */
private data class WindowAnchor(
    val messageId: Long,
    val date: Long,
    /** Messages loaded below the anchor; pages up via loadNewer. */
    val newerLimit: Int = 50, // INITIAL_WINDOW_SIZE (companion is private)
)
