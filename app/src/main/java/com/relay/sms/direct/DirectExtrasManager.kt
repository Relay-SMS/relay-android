/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import android.content.Context
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.di.ApplicationScope
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.e2e.E2eHandshakeHandler
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eSendManager
import com.relay.sms.sync.VpnAddressProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 1:1 direct extras over a WebRTC data channel: typing,
 * presence, and read packets, plus edit/delete mutations
 * and 1:1 encrypted texts riding a channel that is
 * already open. A text never starts a connection — not
 * connected means the encrypted SMS path, exactly as
 * before. Media (flags3 bit 2) lives in its own files
 * ([DirectMediaTransport], [DirectMediaReceiver],
 * [DirectMediaGateImpl]); this class only holds the
 * channel, the pending media acks, and the failure-notice
 * arm, and a media send MAY start a connection inside the
 * same attempt budget.
 *
 * Signaling rides the existing pairwise Olm session as an
 * encrypted payload, so SDP/ICE data (which contains IP
 * addresses) is never clear SMS. The data channel itself is
 * DTLS-encrypted by WebRTC. No Relay server and no TURN relay
 * are involved; one public STUN lookup helps each phone learn
 * its server-reflexive candidate. That means the contact can
 * learn this phone's public IP (or VPN exit IP), which is why
 * the Sending settings expose a direct on/off toggle.
 *
 * Attempt discipline is carrier-cost discipline: setup spends
 * encrypted SMS, so attempts are triggered only by real extras
 * activity in an encrypted 1:1 thread, failures cool down for
 * [DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS], and a warm
 * connection is reused and torn down after an idle stretch.
 * There is no app-open fan-out to Relay contacts.
 */
@Singleton
class DirectExtrasManager @Inject constructor(
    @ApplicationContext internal val context: Context,
    @ApplicationScope internal val appScope: CoroutineScope,
    internal val settings: SettingsRepository,
    internal val peers: E2ePeerRepository,
    internal val sendManager: dagger.Lazy<E2eSendManager>,
    internal val handshakeHandler: dagger.Lazy<E2eHandshakeHandler>,
    internal val blockedRepo: BlockedNumberRepository,
    internal val smsCounter: EncryptedSmsCounter?,
    internal val recorder: E2eFailureRecorder,
    // Applies edit/delete mutations that arrive over
    // direct through the same applier as the SMS path.
    // Lazy both ways (the receive manager holds a lazy
    // reference back here); nullable for hand-built tests.
    internal val receiveManager:
    dagger.Lazy<com.relay.sms.e2e.E2eReceiveManager>? = null,
    // The tunnel-address provider, or null in tests. When
    // a VPN tunnel is the default route its address is the
    // host candidate selection must send first — the same
    // address linked-device dialing advertises and dials
    // first (SYNC_PROTOCOL.md, "VPN / tunnel"); libwebrtc
    // ranks the VPN interface below the underlying
    // network, so priority order alone buries it.
    internal val vpnAddressProvider: VpnAddressProvider? = null,
    // Bounded partial wakelock held while a connected
    // peer is inside its idle window, so screen-off
    // does not freeze the keepalive loop and consent
    // checks (Kristin, 2026-12-30). Null in tests.
    internal val directWakeLock: DirectWakeLock? = null,
    // Direct-media receiver + failure-notice recorder,
    // lazy to keep the graph acyclic (the receiver reaches
    // the receive manager, which holds a lazy reference
    // back here); null in hand-built tests.
    internal val mediaReceiver: dagger.Lazy<DirectMediaReceiver>? = null,
    internal val mediaNoticeRecorder:
    dagger.Lazy<DirectMediaNoticeRecorder>? = null,
    // Chunked-transfer cancel handler for a transfer-cancel
    // packet received on the channel (group media is chunked
    // MMS, never direct-streamed, so its dispatch loop only
    // stops on the cancel tombstone this lands). Lazy: the
    // resender's send funnel reaches the direct media gate,
    // which holds this manager. Null in hand-built tests.
    internal val chunkResender:
    dagger.Lazy<com.relay.sms.e2e.E2eChunkResender>? = null,
) {
    /** Plain diagnostic snapshot for the Details panel bottom. */
    data class DiagnosticStatus(
        val state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED,
        val peerCapable: Boolean? = null,
        val directEnabled: Boolean = true,
        val smsFallbackEnabled: Boolean = false,
        val clientMode: Boolean = false,
        // Direct-state sync (2026-12-29): this snapshot came
        // from the hub phone's `direct_state` frame, not this
        // device's own manager — a linked tablet renders the
        // hub's state (composer placeholder, Details row,
        // Retry through the hub) even though clientMode is
        // true. Only the client direct-state store sets it.
        val hubSynced: Boolean = false,
        val carrierSafeMode: Boolean = false,
        val lastRoute: DirectExtrasPolicy.Route? = null,
        val lastEvent: String = "No direct attempt yet",
        val lastEventAtMs: Long = 0L,
        val lastError: String? = null,
        val lastErrorAtMs: Long = 0L,
        val retryAfterMs: Long = 0L,
        // Attempt diagnostics (Kristin, 2026-12-28): enough
        // to tell where a failed attempt stopped — offer
        // never sent, answer never arrived, ICE checking
        // then failed, no public candidate — without
        // guessing. Candidate lines are counts/types only,
        // never IP addresses, so the readout is safe to
        // screenshot and share.
        val networkNow: String = "Unknown",
        val attemptRole: String? = null,
        val attemptNetwork: String? = null,
        val attemptStartedAtMs: Long = 0L,
        val offerSentAtMs: Long = 0L,
        val offerReceivedAtMs: Long = 0L,
        val answerSentAtMs: Long = 0L,
        val answerReceivedAtMs: Long = 0L,
        val signalResentAtMs: Long = 0L,
        val localCandidatesSent: String? = null,
        val localCandidatesGathered: String? = null,
        val remoteCandidates: String? = null,
        val iceState: String? = null,
        val iceGatheringState: String? = null,
        val signalingState: String? = null,
        val connectionState: String? = null,
        val channelState: String? = null,
        val selectedPair: String? = null,
        val lastIceError: String? = null,
        val lastIceErrorAtMs: Long = 0L,
        // Lifetime of the last established connection and
        // the short-lived-drop streak driving the
        // automatic reconnect backoff, so churn reads as
        // numbers instead of a Diagnostics total.
        val lastConnectionLifetimeMs: Long = 0L,
        val unstableStreak: Int = 0,
    )

    internal class PeerState {
        var connection: PeerConnection? = null
        var channel: DataChannel? = null
        var state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED
        var sessionId: Long = 0L
        var initiator: Boolean = false
        var lastFailureAtMs: Long = 0L
        var lastAttemptStartedAtMs: Long = 0L
        var connectedAtMs: Long = 0L
        var lastRoute: DirectExtrasPolicy.Route? = null
        var lastEvent: String = "No direct attempt yet"
        var lastEventAtMs: Long = 0L
        var lastError: String? = null
        var lastErrorAtMs: Long = 0L
        var latestPresence: ByteArray? = null
        var latestRead: ByteArray? = null
        var timeoutJob: Job? = null
        var idleJob: Job? = null
        var recoveryJob: Job? = null
        var keepaliveJob: Job? = null
        var iceDisconnectedAtMs: Long = 0L
        var gathering: CompletableDeferred<Unit>? = null

        // Last offer/answer payload sent for the live attempt,
        // kept so one radio-rejected fragment can resend the
        // same signal once (see DirectExtrasPolicy.signalRetryDue).
        var lastSignalPayload: ByteArray? = null
        var lastSignalSubId: Int? = null
        var signalRetryUsed: Boolean = false
        var lastExtrasSubId: Int? = null
        var attemptStarting: Boolean = false

        // A bounded attempt was armed by a thread open /
        // manual Retry (THREAD) or a media send (MEDIA):
        // its failure leaves the in-thread direct-failure
        // pill of the matching kind. Cleared on connect,
        // on a suppressed attempt, and when the failure
        // is reported. A media arm's kind is parked in
        // [pendingMediaNoticeKind] until the MMS fallback
        // decision is real.
        var failureNoticeArm: DirectFailureNoticePolicy.Arm? = null

        // Session whose late answer already revived one fresh
        // attempt (see DirectFailureNoticePolicy.lateAnswerReviveDue):
        // one revive per failed session, never a loop.
        var revivedSessionId: Long = 0L
        var pendingMediaNoticeKind:
            com.relay.sms.data.local.db.entity.E2eNoticeKind? = null

        // Attempt diagnostics; reset by beginAttemptDiagnostics
        // at each offer/answer start, kept after failure so
        // Details shows where the last attempt stopped.
        var attemptNetwork: String? = null
        var attemptStartedAtMs: Long = 0L
        var offerSentAtMs: Long = 0L
        var offerReceivedAtMs: Long = 0L
        var answerSentAtMs: Long = 0L
        var answerReceivedAtMs: Long = 0L
        var signalResentAtMs: Long = 0L
        var localCandidatesSent: String? = null
        val gatheredCandidates = mutableListOf<Pair<String, Boolean>>()
        var remoteCandidates: String? = null
        var iceState: String? = null
        var iceGatheringState: String? = null
        var signalingState: String? = null
        var connectionState: String? = null
        var channelState: String? = null
        var selectedPair: String? = null
        var lastIceError: String? = null
        var lastIceErrorAtMs: Long = 0L
        var unstableStreak: Int = 0
        var lastAnswerStartedAtMs: Long = 0L
        var lastConnectionLifetimeMs: Long = 0L

        // Inbound data-channel packets only; outbound is
        // stamped separately so the advanced log can tell
        // "peer went silent" from "we stopped sending".
        var lastPacketAtMs: Long = 0L
        var lastOutboundPacketAtMs: Long = 0L

        // Keepalive accounting, kept apart from the real
        // packet stamps above so the advanced log can tell
        // "path alive, peer quiet" (pongs flowing) from
        // "path dead" (pings sent, no pong) instead of the
        // ping traffic masking the silence it probes.
        var keepaliveSeq: Long = 0L
        var lastPingSentAtMs: Long = 0L
        var lastPongAtMs: Long = 0L
        var pingsSent: Int = 0
        var pongsReceived: Int = 0
        var lastPresenceHeartbeatAtMs: Long = 0L
        var presenceHeartbeatsSent: Int = 0
        var lastInboundPresence: ByteArray? = null

        // Advanced-log diagnosis of ~30s consent loss
        // (Kristin, 2026-12-29): network/app state at
        // attempt and at connect, to compare against the
        // values at drop; ICE transition timeline; how
        // long the last ICE interruption lasted; and a
        // throttle stamp so backoff-suppressed entries
        // cannot flood the log.
        var attemptAppState: String? = null
        var connectedNetwork: String? = null
        var connectedAppState: String? = null
        val iceTransitions = mutableListOf<String>()
        var lastIceDisconnectedMs: Long = 0L
        var lastBackoffLogAtMs: Long = 0L
        var lastBackoffLogKey: String? = null

        // Expanded-candidate retry (Kristin, 2026-12-29):
        // candidates the last signal omitted, whether that
        // signal was already expanded, and when a capped
        // setup failure armed the one expanded retry.
        var lastSignalOmittedCandidates: Int = 0
        var lastSignalExpanded: Boolean = false
        var expandedRetryArmedAtMs: Long = 0L

        // Whether the last signal carried the VPN tunnel
        // host candidate: "none" (no tunnel was the
        // default route), "not-gathered" (tunnel up, but
        // libwebrtc gathered no host candidate on it), or
        // "sent". Never the address itself. This is what
        // separates a gathering failure from a selection
        // failure on the next LTE + VPN test.
        var tunnelCandidate: String? = null
    }

    internal val lock = Any()
    internal val pendingMutationAcks =
        mutableMapOf<Long, CompletableDeferred<Boolean>>()
    internal val pendingTextAcks =
        mutableMapOf<Long, CompletableDeferred<Boolean>>()
    internal val pendingReactionAcks =
        mutableMapOf<Long, CompletableDeferred<Boolean>>()
    internal val pendingGroupAcks =
        mutableMapOf<Long, CompletableDeferred<Boolean>>()
    internal val pendingMediaAcks =
        mutableMapOf<Long, CompletableDeferred<DirectMediaCodec.Ack>>()

    /**
     * Kristin 2026-12-31 — transfer ids the peer cancelled
     * over the direct channel (receiver hit cancel). The
     * media gate polls this beside its local tombstone, so
     * the in-flight chunk stops and no next chunk starts,
     * with no MMS fallback and no SMS spent. Bounded by
     * pruning on insert; a tid is single-use.
     */
    internal val peerCancelledTransfers = mutableSetOf<String>()
    internal val peerStates = mutableMapOf<String, PeerState>()

    // Automatic offer starts across peers, for the global
    // hourly budget; pruned on each check.
    internal val automaticAttemptStartsMs = mutableListOf<Long>()
    internal val capableCache = mutableMapOf<String, Boolean>()
    internal val random = SecureRandom()

    internal val statesState = MutableStateFlow<Map<String, DirectExtrasPolicy.ConnectionState>>(
        emptyMap(),
    )

    /** Connection state by canonical peer address, for the thread indicator. */
    val states: StateFlow<Map<String, DirectExtrasPolicy.ConnectionState>> =
        statesState.asStateFlow()

    internal val diagnosticsState =
        MutableStateFlow<Map<String, DiagnosticStatus>>(emptyMap())

    /** Per-peer success/error output for Details; no addresses in text. */
    val diagnostics: StateFlow<Map<String, DiagnosticStatus>> =
        diagnosticsState.asStateFlow()

    @Volatile
    internal var factory: PeerConnectionFactory? = null

    init {
        // Turning direct off closes live channels immediately;
        // extras then follow the SMS fallback rule.
        appScope.launch {
            settings.state.collect { appSettings ->
                if (!appSettings.encryption.directExtras ||
                    appSettings.mode == DeviceMode.CLIENT
                ) {
                    closeAll("disabled")
                }
                synchronized(lock) { peerStates.keys.toList() }
                    .forEach { publishState(it) }
            }
        }
        // Prewarm + keep current the direct-capability cache
        // from the persisted peer flags. Without this the
        // cache is empty at process start and stale-false
        // after a peer declares support mid-session, and the
        // first extras packet routed before the async
        // refresh landed read "not capable" and spent an SMS
        // even with SMS fallback off (Kristin, 2026-12-28).
        // The policy also pauses on unknown capability as a
        // belt-and-suspenders guard for the window before
        // the first emission lands.
        appScope.launch {
            runCatching {
                peers.observeAllPeers().collect { rows ->
                    synchronized(lock) {
                        rows.forEach { row ->
                            capableCache[row.address.canonicalPhone()] =
                                row.webrtcExtrasCapable
                        }
                    }
                }
            }
        }
    }

    /**
     * Routes one 1:1 extras packet. DIRECT means the packet
     * was handed to the data channel; SMS_FALLBACK means the
     * caller sends it by data SMS as today; PAUSED means the
     * caller treats it as sent (dedupe/coalescing advance)
     * but nothing leaves the phone until direct connects, at
     * which point the latest presence/read state resyncs.
     *
     * [subId] stays nullable end to end (null = system
     * default subscription), exactly like the presence
     * data SMS and every other control send. It used to be
     * flattened to -1 here, so the offer went out through
     * `createForSubscriptionId(-1)` — a manager bound to
     * INVALID_SUBSCRIPTION_ID, unlike any working send
     * path — and its fragments were rejected with
     * RESULT_NO_DEFAULT_SMS_APP (Kristin, 2026-12-28).
     */
    fun route(address: String, packet: ByteArray, subId: Int?): DirectExtrasPolicy.Route {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty() || !DirectExtrasPolicy.isDirectPacket(packet)) {
            return DirectExtrasPolicy.Route.SMS_FALLBACK
        }
        val encryption = settings.state.value.encryption
        val peer = synchronized(lock) {
            peerStates.getOrPut(canonical) { PeerState() }.also {
                cacheLatest(it, packet)
                it.lastExtrasSubId = subId
            }
        }
        val capable = synchronized(lock) { capableCache[canonical] }
        val connected = synchronized(lock) {
            peer.state == DirectExtrasPolicy.ConnectionState.CONNECTED &&
                peer.channel?.state() == DataChannel.State.OPEN &&
                // ICE interrupted (app minimized/frozen,
                // network blip): the channel object still
                // reads OPEN but packets blackhole. Pause
                // and cache instead; the kept-alive
                // connection either recovers on return
                // (zero SMS) or is replaced then.
                peer.iceDisconnectedAtMs <= 0L
        }
        if (connected && encryption.directExtras &&
            settings.state.value.mode != DeviceMode.CLIENT
        ) {
            val channel = synchronized(lock) { peer.channel }
            if (channel != null && sendOnChannel(channel, packet)) {
                stampOutboundPacket(canonical)
                smsCounter?.recordDirectExtraCarried()
                touchIdle(canonical)
                noteRoute(canonical, DirectExtrasPolicy.Route.DIRECT, "Extra sent directly")
                return DirectExtrasPolicy.Route.DIRECT
            }
            fail(canonical, "channel send refused")
        }
        if (encryption.directExtras &&
            settings.state.value.mode != DeviceMode.CLIENT &&
            !settings.state.value.sending.carrierSafeMode
        ) {
            maybeAttempt(canonical, subId, capable)
        }
        val route = DirectExtrasPolicy.route(
            directEnabled = encryption.directExtras,
            smsFallbackEnabled = encryption.smsFallbackExtras,
            connected = false,
        )
        if (route == DirectExtrasPolicy.Route.PAUSED) {
            smsCounter?.recordFallbackExtraSuppressed()
        }
        noteRoute(
            canonical,
            route,
            when {
                route == DirectExtrasPolicy.Route.PAUSED && capable == null ->
                    "Extra paused: checking peer direct support, SMS fallback is off"
                route == DirectExtrasPolicy.Route.PAUSED ->
                    "Extra paused: direct is not connected and SMS fallback is off"
                route == DirectExtrasPolicy.Route.SMS_FALLBACK ->
                    "Extra sent by SMS fallback"
                else -> "Extra sent directly"
            },
        )
        return route
    }

    /**
     * Records Diagnostics fallback attribution after the
     * caller confirms the radio accepted an SMS-fallback
     * extra. Only force-enabled fallback to a direct-capable
     * peer counts; old-peer and direct-off SMS extras are the
     * pre-existing behavior, not fallback spend.
     */
    fun noteFallbackSent(address: String) {
        val canonical = address.canonicalPhone()
        val encryption = settings.state.value.encryption
        val capable = synchronized(lock) { capableCache[canonical] } == true
        if (capable && encryption.directExtras && encryption.smsFallbackExtras) {
            smsCounter?.recordFallbackExtraAttribution()
        }
    }

    /** Current diagnostic snapshot, including "no attempt yet". */
    fun diagnosticStatus(address: String): DiagnosticStatus {
        val canonical = address.canonicalPhone()
        publishState(canonical)
        return diagnosticsState.value[canonical] ?: DiagnosticStatus()
    }

    /**
     * Real thread activity (returning to the thread and
     * viewing it) that may not produce an extras packet:
     * a coalesced or flap-grace-cancelled presence packet
     * is suppressed before routing, so without this poke
     * a cleanly disconnected channel stayed down until
     * the user typed or tapped Retry direct (Kristin,
     * 2026-12-28). Connected channels just reset their
     * idle teardown; a clean disconnect starts one
     * automatic attempt. A failed setup is left to its
     * cooldown readout and manual Retry.
     */
    fun onExtrasActivity(address: String, subId: Int?) {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT ||
            appSettings.sending.carrierSafeMode
        ) {
            return
        }
        val state = synchronized(lock) { peerStates[canonical]?.state }
        when (state) {
            DirectExtrasPolicy.ConnectionState.CONNECTED -> {
                touchIdle(canonical)
                // Returned to the thread with ICE still
                // interrupted: give the kept-alive
                // connection a short window to recover
                // now the app is foreground again (zero
                // SMS); only if it stays down is it
                // replaced by one fresh setup attempt.
                val interrupted = synchronized(lock) {
                    (peerStates[canonical]?.iceDisconnectedAtMs ?: 0L) > 0L
                }
                if (interrupted) armRecoveryCheck(canonical, subId)
            }
            DirectExtrasPolicy.ConnectionState.DISCONNECTED, null -> {
                val capable = synchronized(lock) { capableCache[canonical] }
                if (capable != false) {
                    // Thread-open attempt: arm the failure
                    // pill (the recorder itself checks the
                    // peer declared direct extras). A media
                    // arm already waiting on this attempt
                    // keeps its media variant.
                    synchronized(lock) {
                        val peer = peerStates.getOrPut(canonical) {
                            PeerState()
                        }
                        if (peer.failureNoticeArm == null) {
                            peer.failureNoticeArm =
                                DirectFailureNoticePolicy.Arm.THREAD
                        }
                    }
                    maybeAttempt(canonical, subId, capable)
                }
            }
            else -> Unit
        }
    }

    /** True when [address] currently has an open direct channel. */
    fun isConnected(address: String): Boolean {
        val canonical = address.canonicalPhone()
        return synchronized(lock) {
            val peer = peerStates[canonical] ?: return false
            peer.state == DirectExtrasPolicy.ConnectionState.CONNECTED &&
                peer.channel?.state() == DataChannel.State.OPEN
        }
    }

    /**
     * The usable channel for an ack-gated send, waiting out a
     * brief ICE interruption inside [budgetMs] (see
     * [DirectExtrasPolicy.directSendWait]): the composer
     * already reads Relay direct in that state, so refusing
     * instantly spent an SMS and lost the bolt. Returns the
     * channel plus the ack budget left; null means fall back
     * to SMS exactly once. Never starts a connection.
     */
    private suspend fun awaitDirectChannel(
        canonical: String,
        budgetMs: Long,
    ): Pair<DataChannel, Long>? {
        val startedMs = System.currentTimeMillis()
        while (true) {
            val elapsedMs = System.currentTimeMillis() - startedMs
            val snapshot = synchronized(lock) {
                val peer = peerStates[canonical]
                Triple(peer?.state, (peer?.iceDisconnectedAtMs ?: 0L) > 0L, peer?.channel)
            }
            when (
                DirectExtrasPolicy.directSendWait(
                    snapshot.first,
                    snapshot.second,
                    elapsedMs,
                    budgetMs,
                )
            ) {
                DirectExtrasPolicy.DirectSendWait.SEND -> {
                    val channel = snapshot.third ?: return null
                    return channel to (budgetMs - elapsedMs).coerceAtLeast(1L)
                }
                DirectExtrasPolicy.DirectSendWait.WAIT ->
                    delay(minOf(100L, (budgetMs - elapsedMs).coerceAtLeast(1L)))
                DirectExtrasPolicy.DirectSendWait.REFUSE -> return null
            }
        }
    }

    /**
     * Sends one edit/delete mutation over the live direct
     * channel and waits for the peer's ack. `true` only
     * when the peer acked applying it, so the caller can
     * skip SMS entirely; `false` (not connected, ICE
     * interrupted, send refused, or no ack inside
     * [DirectExtrasPolicy.MUTATION_ACK_TIMEOUT_MS]) means
     * the caller falls back to the encrypted SMS packet
     * exactly once. The receiver's same-revision replay
     * is idempotent, so ack-timeout plus SMS fallback
     * cannot double-apply. Never starts a connection:
     * mutations ride a channel that is already up, they
     * do not spend setup SMS to create one.
     */
    @Suppress("ReturnCount")
    suspend fun sendMutationDirect(
        address: String,
        isDelete: Boolean,
        payload: ByteArray,
    ): Boolean {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return false
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT
        ) {
            return false
        }
        val (channel, ackBudgetMs) = awaitDirectChannel(
            canonical,
            DirectExtrasPolicy.MUTATION_ACK_TIMEOUT_MS,
        ) ?: return false
        val opId = random.nextLong()
        val ack = CompletableDeferred<Boolean>()
        synchronized(lock) { pendingMutationAcks[opId] = ack }
        val packet = runCatching {
            DirectMutationCodec.encodeMutation(opId, isDelete, payload)
        }.getOrNull()
        if (packet == null || !sendOnChannel(channel, packet)) {
            synchronized(lock) { pendingMutationAcks.remove(opId) }
            return false
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val acked = kotlinx.coroutines.withTimeoutOrNull(
            ackBudgetMs,
        ) { ack.await() } == true
        synchronized(lock) { pendingMutationAcks.remove(opId) }
        if (acked) {
            smsCounter?.recordDirectMutationCarried()
            noteEvent(
                canonical,
                if (isDelete) {
                    "Delete carried directly, peer acked"
                } else {
                    "Edit carried directly, peer acked"
                },
            )
        } else {
            noteEvent(
                canonical,
                "Direct edit/delete not acked; falling back to SMS once",
                error = true,
            )
        }
        return acked
    }

    /**
     * Sends one 1:1 reaction (set / change / remove) over
     * the live direct channel and waits for the peer's
     * ack, mirroring [sendMutationDirect]. `true` only
     * when the peer acked folding it, so the caller can
     * skip SMS entirely; `false` (direct off, client mode,
     * blocked, not connected, ICE interrupted, send
     * refused, or no ack inside
     * [DirectExtrasPolicy.REACTION_ACK_TIMEOUT_MS] — an
     * older direct build drops the unknown type and never
     * acks) means the caller falls back to the encrypted
     * SMS packet exactly once. The receiver's tapback fold
     * is idempotent, so ack-timeout plus SMS fallback
     * cannot double-apply. Never starts a connection: a
     * reaction rides a channel that is already up, it does
     * not spend setup SMS to create one.
     */
    @Suppress("ReturnCount")
    suspend fun sendReactionDirect(
        address: String,
        tapbackBody: String,
        sentAtMs: Long,
    ): Boolean {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return false
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT
        ) {
            return false
        }
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            return false
        }
        val (channel, ackBudgetMs) = awaitDirectChannel(
            canonical,
            DirectExtrasPolicy.REACTION_ACK_TIMEOUT_MS,
        ) ?: return false
        val opId = random.nextLong()
        val ack = CompletableDeferred<Boolean>()
        synchronized(lock) { pendingReactionAcks[opId] = ack }
        val packet = runCatching {
            DirectReactionCodec.encodeReaction(opId, sentAtMs, tapbackBody)
        }.getOrNull()
        if (packet == null || !sendOnChannel(channel, packet)) {
            synchronized(lock) { pendingReactionAcks.remove(opId) }
            return false
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val acked = kotlinx.coroutines.withTimeoutOrNull(
            ackBudgetMs,
        ) { ack.await() } == true
        synchronized(lock) { pendingReactionAcks.remove(opId) }
        if (acked) {
            smsCounter?.recordDirectReactionCarried()
            noteEvent(canonical, "Reaction carried directly, peer acked")
        } else {
            noteEvent(
                canonical,
                "Direct reaction not acked; falling back to SMS once",
                error = true,
            )
        }
        return acked
    }

    /**
     * Sends one encrypted group fragment set to ONE member
     * over their already-open 1:1 direct channel and waits
     * for their ack (Kristin 2027-01-01, Relay direct
     * groups). Partial direct is the design: connected
     * members ride direct, unconnected members get exactly
     * one encrypted SMS fragment set from the caller.
     * `true` only when the member acked reassembly +
     * sender-key decrypt; `false` (direct off, client mode,
     * blocked, not connected, send refused, oversized set,
     * or no ack inside [DirectExtrasPolicy
     * .GROUP_ACK_TIMEOUT_MS] — an older build drops the
     * unknown type and never acks) means SMS fallback for
     * this member exactly once. Fragment-id dedupe on the
     * receiver makes ack-timeout plus fallback safe. Never
     * starts a connection here: group thread open pokes
     * each member through the bounded attempt path, a send
     * itself spends no setup SMS.
     */
    @Suppress("ReturnCount")
    suspend fun sendGroupFragmentsDirect(
        address: String,
        fragments: List<String>,
    ): Boolean {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return false
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT
        ) {
            return false
        }
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            return false
        }
        val (channel, ackBudgetMs) = awaitDirectChannel(
            canonical,
            DirectExtrasPolicy.GROUP_ACK_TIMEOUT_MS,
        ) ?: return false
        val opId = random.nextLong()
        val ack = CompletableDeferred<Boolean>()
        synchronized(lock) { pendingGroupAcks[opId] = ack }
        val packet = DirectGroupCodec.encodeGroupFragments(opId, fragments)
        if (packet == null || !sendOnChannel(channel, packet)) {
            synchronized(lock) { pendingGroupAcks.remove(opId) }
            return false
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val acked = kotlinx.coroutines.withTimeoutOrNull(
            ackBudgetMs,
        ) { ack.await() } == true
        synchronized(lock) { pendingGroupAcks.remove(opId) }
        if (acked) {
            smsCounter?.recordDirectGroupCarried()
            noteEvent(canonical, "Group message carried directly, member acked")
        } else {
            noteEvent(
                canonical,
                "Direct group message not acked; falling back to SMS once",
                error = true,
            )
        }
        return acked
    }

    /**
     * Sends one identified 1:1 text envelope over the live
     * direct channel and waits for the peer's ack. `true`
     * only when the peer acked its durable insert, so the
     * caller can skip SMS entirely and mark the row
     * DELIVERED; `false` (peer never declared flags3 bit 1,
     * direct off, client mode, blocked, not connected, ICE
     * interrupted, send refused, or no ack inside
     * [DirectExtrasPolicy.TEXT_ACK_TIMEOUT_MS] — an older
     * direct build drops the unknown type and never acks)
     * means the caller falls back to the encrypted SMS
     * fragments exactly once. The envelope UUID dedupes a
     * late direct copy against that fallback, so the text
     * lands exactly once either way. Never starts a
     * connection, and carrier-safe mode does not block
     * riding a channel that is already open (it spends no
     * SMS) — it only stops new setup, which this never does.
     * The SMS fallback extras toggle does not apply: a user
     * message always falls back to SMS, never pauses.
     */
    @Suppress("ReturnCount")
    suspend fun sendTextDirect(
        address: String,
        isReply: Boolean,
        envelope: ByteArray,
        sentAtMs: Long,
    ): Boolean {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return false
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT
        ) {
            return false
        }
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            return false
        }
        val capable = runCatching {
            peers.laterCapabilityFlags(canonical).directTextCapable
        }.getOrDefault(false)
        if (!capable) return false
        val (channel, ackBudgetMs) = awaitDirectChannel(
            canonical,
            DirectExtrasPolicy.TEXT_ACK_TIMEOUT_MS,
        ) ?: return false
        val opId = random.nextLong()
        val ack = CompletableDeferred<Boolean>()
        synchronized(lock) { pendingTextAcks[opId] = ack }
        val packet = runCatching {
            DirectTextCodec.encodeText(
                opId,
                sentAtMs,
                if (isReply) DirectTextCodec.Kind.REPLY else DirectTextCodec.Kind.IDENTIFIED,
                envelope,
            )
        }.getOrNull()
        if (packet == null || !sendOnChannel(channel, packet)) {
            synchronized(lock) { pendingTextAcks.remove(opId) }
            return false
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val acked = kotlinx.coroutines.withTimeoutOrNull(
            ackBudgetMs,
        ) { ack.await() } == true
        synchronized(lock) { pendingTextAcks.remove(opId) }
        if (acked) {
            smsCounter?.recordDirectTextCarried()
            noteEvent(canonical, "Text carried directly, peer acked")
        } else {
            noteEvent(
                canonical,
                "Direct text not acked; falling back to SMS once",
                error = true,
            )
        }
        return acked
    }

    /**
     * Manual retry from Details: bypasses only the automatic
     * 30-minute failure cooldown so network combinations can
     * be tried deliberately (both Wi-Fi, both mobile data,
     * VPN on/off). One tap starts at most one offer; a live
     * or connecting channel is left alone, and direct-off,
     * client mode, carrier-safe mode, blocked peers, and
     * peers without declared support still refuse.
     */
    fun retryDirect(address: String) {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT ||
            appSettings.sending.carrierSafeMode
        ) {
            noteEvent(
                canonical,
                "Manual direct retry refused: direct off, client mode, or carrier-safe mode",
                error = true,
            )
            return
        }
        val subId = synchronized(lock) {
            peerStates[canonical]?.lastExtrasSubId
        }
        val capable = synchronized(lock) { capableCache[canonical] }
        noteEvent(canonical, "Manual direct retry requested")
        // A deliberate tap that runs and fails (or finds
        // no path to try) leaves the same pill a
        // thread-open attempt would; a suppressed tap
        // (already connected/connecting, manual floor)
        // clears the arm in maybeAttempt and pills
        // nothing. A media arm is never downgraded.
        synchronized(lock) {
            val peer = peerStates.getOrPut(canonical) { PeerState() }
            if (peer.failureNoticeArm == null) {
                peer.failureNoticeArm =
                    DirectFailureNoticePolicy.Arm.THREAD
            }
        }
        maybeAttempt(canonical, subId, capable, manual = true)
    }

    /**
     * Handles one decrypted signaling payload from [address].
     * Only authenticated Olm payloads reach here; malformed,
     * blocked, disabled, client-mode, and replayed signals are
     * dropped without spending anything.
     */
    suspend fun onSignal(address: String, payload: ByteArray, subId: Int) {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty()) return
        val signal = DirectSignalCodec.decode(payload) ?: run {
            noteEvent(canonical, "Direct signal received but could not be read", error = true)
            return
        }
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT ||
            appSettings.sending.carrierSafeMode
        ) {
            noteEvent(
                canonical,
                "Direct signal ignored: direct off, client mode, or carrier-safe mode",
                error = true,
            )
            return
        }
        if (runCatching { blockedRepo.isBlocked(canonical) }.getOrDefault(true)) {
            noteEvent(canonical, "Direct signal ignored: peer is blocked", error = true)
            return
        }
        synchronized(lock) { capableCache[canonical] = true }
        noteEvent(
            canonical,
            if (signal.kind == DirectSignalCodec.Kind.OFFER) {
                "Direct offer received"
            } else {
                "Direct answer received"
            },
        )
        when (signal.kind) {
            DirectSignalCodec.Kind.OFFER -> onOffer(canonical, signal, subId)
            DirectSignalCodec.Kind.ANSWER -> onAnswer(canonical, signal)
        }
    }

    // Guard-clause shape: each early return is one refusal
    // reason (replay, glare, busy, factory, SDP, candidates).
    @Suppress("ReturnCount")
    private suspend fun onOffer(
        canonical: String,
        signal: DirectSignalCodec.Signal,
        subId: Int,
    ) {
        val existing = synchronized(lock) { peerStates[canonical] }
        if (existing != null) {
            val state = synchronized(lock) { existing.state }
            val existingSession = synchronized(lock) { existing.sessionId }
            val initiator = synchronized(lock) { existing.initiator }
            when {
                state == DirectExtrasPolicy.ConnectionState.CONNECTED -> {
                    noteEvent(
                        canonical,
                        "Direct offer received but ignored: already connected",
                    )
                    return
                }
                existingSession == signal.sessionId -> {
                    noteEvent(
                        canonical,
                        "Direct offer received but ignored: same session (replay/duplicate)",
                    )
                    return
                }
                state == DirectExtrasPolicy.ConnectionState.CONNECTING && initiator -> {
                    if (DirectExtrasPolicy.localOfferWins(existingSession, signal.sessionId)) {
                        noteEvent(
                            canonical,
                            "Direct offer received but ignored: glare, local offer wins",
                        )
                        return
                    }
                    closePeer(canonical, "glare lost")
                }
                state == DirectExtrasPolicy.ConnectionState.CONNECTING -> {
                    noteEvent(
                        canonical,
                        "Direct offer received but ignored: already connecting",
                    )
                    return
                }
            }
        }
        // Answers spend setup SMS too and previously had
        // no bound. Refuse a too-soon repeat offer instead
        // of answering into churn; the initiator's own
        // backoff normally prevents this, so a refusal
        // here means a manual/old-build peer is cycling.
        val answerDue = synchronized(lock) {
            DirectExtrasPolicy.answerDue(
                peerStates[canonical]?.lastAnswerStartedAtMs ?: 0L,
                System.currentTimeMillis(),
            )
        }
        if (!answerDue) {
            recorder.recordEvent(
                "direct-answer-suppressed",
                "reason=answer-spacing" + diagnosticSummary(canonical),
            )
            noteEvent(
                canonical,
                "Direct offer received but not answered: " +
                    "answer spacing bound (setup SMS protection)",
                error = true,
            )
            return
        }
        // Expanded answer only when our last capped
        // answer omitted candidates and failed inside
        // the arm window; the arm is consumed here so an
        // expanded failure cannot re-arm itself. Answer
        // spacing above already bounded this attempt.
        val expandedAnswer = synchronized(lock) {
            val peer = peerStates.getOrPut(canonical) { PeerState() }
            val due = DirectExtrasPolicy.expandedRetryDue(
                armedAtMs = peer.expandedRetryArmedAtMs,
                lastOmittedCandidates = peer.lastSignalOmittedCandidates,
                lastWasExpanded = peer.lastSignalExpanded,
                manual = false,
                nowMs = System.currentTimeMillis(),
            )
            if (due) peer.expandedRetryArmedAtMs = 0L
            peer.lastSignalOmittedCandidates = 0
            peer.lastSignalExpanded = false
            due
        }
        val connection = createConnection(canonical) ?: run {
            markFailure(canonical, "factory unavailable")
            return
        }
        val peer = synchronized(lock) {
            peerStates.getOrPut(canonical) { PeerState() }.also {
                it.connection = connection
                it.sessionId = signal.sessionId
                it.initiator = false
                it.state = DirectExtrasPolicy.ConnectionState.CONNECTING
                // Stamp the attempt clock on answering too:
                // without it, a drop after an answered
                // session left this phone free to offer
                // immediately while the peer also
                // re-offered, spending glare signals.
                val now = System.currentTimeMillis()
                it.lastAttemptStartedAtMs = now
                it.lastAnswerStartedAtMs = now
            }
        }
        beginAttemptDiagnostics(canonical)
        updateDiagnostics(canonical) {
            it.offerReceivedAtMs = System.currentTimeMillis()
            it.remoteCandidates = signalCandidateSummary(signal)
        }
        noteEvent(canonical, "Direct offer received")
        publishState(canonical)
        armTimeout(canonical)
        val remote = SessionDescription(
            SessionDescription.Type.OFFER,
            DirectSignalCodec.toSdp(signal),
        )
        if (!setRemote(connection, remote)) {
            fail(canonical, "remote offer rejected")
            return
        }
        val answer = createDescription(connection, answer = true)
        if (answer == null || !setLocal(connection, answer)) {
            fail(canonical, "answer create failed")
            return
        }
        awaitGathering(canonical)
        val localSdp = runCatching { connection.localDescription?.description }.getOrNull()
        val tunnelIp = currentTunnelIp()
        val answerSignal = localSdp?.let {
            DirectSignalCodec.fromSdp(
                DirectSignalCodec.Kind.ANSWER,
                signal.sessionId,
                it,
                expanded = expandedAnswer,
                preferredHostAddress = tunnelIp,
            )
        }
        if (answerSignal == null) {
            fail(canonical, "answer had no usable candidates")
            return
        }
        updateDiagnostics(canonical) {
            it.localCandidatesSent = signalCandidateSummary(answerSignal)
            it.lastSignalOmittedCandidates = answerSignal.omittedCandidates
            it.lastSignalExpanded = expandedAnswer
            it.tunnelCandidate = tunnelCandidateLabel(tunnelIp, answerSignal)
        }
        if (expandedAnswer) {
            recorder.recordEvent(
                "direct-expanded-retry",
                "kind=answer candidatesSent=${answerSignal.candidates.size}" +
                    " omitted=${answerSignal.omittedCandidates}" +
                    diagnosticSummary(canonical),
            )
        }
        val payload = DirectSignalCodec.encode(answerSignal)
        synchronized(lock) {
            peer.lastSignalPayload = payload
            peer.lastSignalSubId = subId
            peer.signalRetryUsed = false
        }
        val outcome = sendManager.get().sendWebRtcSignal(
            canonical,
            payload,
            subId,
        )
        if (outcome !is com.relay.sms.core.result.Outcome.Success) {
            fail(canonical, "answer signaling send refused")
        } else {
            // Same dispatch-verdict race as the offer path:
            // stamp the dispatch, but never overwrite a
            // failure that landed during pacing.
            updateDiagnostics(canonical) {
                it.answerSentAtMs = System.currentTimeMillis()
            }
            val stillConnecting = synchronized(lock) {
                peerStates[canonical]?.let {
                    it.state == DirectExtrasPolicy.ConnectionState.CONNECTING &&
                        it.sessionId == signal.sessionId
                } ?: false
            }
            if (stillConnecting) {
                noteEvent(canonical, "Direct answer sent by encrypted SMS")
            }
        }
    }

    private suspend fun onAnswer(canonical: String, signal: DirectSignalCodec.Signal) {
        val peer = synchronized(lock) { peerStates[canonical] }
        if (peer == null) {
            noteEvent(
                canonical,
                "Direct answer received but ignored: no live attempt",
                error = true,
            )
            return
        }
        val matches = synchronized(lock) {
            peer.initiator &&
                peer.sessionId == signal.sessionId &&
                peer.state == DirectExtrasPolicy.ConnectionState.CONNECTING
        }
        if (!matches) {
            // Late answer (Kristin log 2027-01-01): the
            // answer SMS outlived the 30-second connect
            // window, so the attempt already timed out into
            // the 30-minute cooldown — yet the peer just
            // proved itself alive. Revive ONE fresh bounded
            // attempt for this exact session instead of
            // ignoring the proof; the automatic gates
            // (global hourly budget included) still apply,
            // only the disproved cooldown is cleared.
            val nowMs = System.currentTimeMillis()
            val revive = synchronized(lock) {
                val due = DirectFailureNoticePolicy.lateAnswerReviveDue(
                    state = peer.state,
                    initiator = peer.initiator,
                    sessionMatches = peer.sessionId == signal.sessionId,
                    lastFailureAtMs = peer.lastFailureAtMs,
                    alreadyRevived = peer.revivedSessionId == signal.sessionId,
                    nowMs = nowMs,
                )
                if (due) {
                    peer.revivedSessionId = signal.sessionId
                    peer.lastFailureAtMs = 0L
                    peer.state = DirectExtrasPolicy.ConnectionState.DISCONNECTED
                    // The revive is the bounded exception to
                    // reconnect spacing: backdate the attempt
                    // stamp so spacing passes, while the
                    // global automatic budget still counts
                    // this offer in maybeAttempt.
                    peer.lastAttemptStartedAtMs =
                        nowMs - DirectExtrasPolicy.RECONNECT_MIN_INTERVAL_MS
                    if (peer.failureNoticeArm == null) {
                        peer.failureNoticeArm =
                            DirectFailureNoticePolicy.Arm.THREAD
                    }
                }
                due
            }
            if (revive) {
                noteEvent(
                    canonical,
                    "Direct answer arrived after the connect " +
                        "timeout; peer is alive, retrying once",
                )
                recorder.recordEvent(
                    "direct-late-answer-revive",
                    "reason=answer-after-timeout" +
                        diagnosticSummary(canonical),
                )
                publishState(canonical)
                val subId = synchronized(lock) { peer.lastExtrasSubId }
                maybeAttempt(canonical, subId, capable = true)
            } else {
                noteEvent(
                    canonical,
                    "Direct answer received but ignored: " +
                        "did not match the live attempt",
                    error = true,
                )
            }
            return
        }
        updateDiagnostics(canonical) {
            it.answerReceivedAtMs = System.currentTimeMillis()
            it.remoteCandidates = signalCandidateSummary(signal)
        }
        val connection = synchronized(lock) { peer.connection } ?: return
        val remote = SessionDescription(
            SessionDescription.Type.ANSWER,
            DirectSignalCodec.toSdp(signal),
        )
        if (!setRemote(connection, remote)) {
            fail(canonical, "remote answer rejected")
        }
    }

    internal fun onChannelOpen(canonical: String, recovered: Boolean = false) {
        val resync = synchronized(lock) {
            val peer = peerStates[canonical] ?: return
            peer.state = DirectExtrasPolicy.ConnectionState.CONNECTED
            // Keep the original connect stamp across an
            // ICE interruption/recovery, or lifetime and
            // the unstable-streak math read the recovery
            // as a brand-new connection.
            if (peer.connectedAtMs <= 0L) {
                peer.connectedAtMs = System.currentTimeMillis()
                peer.connectedNetwork = currentNetworkLabel()
                peer.connectedAppState = appForegroundLabel()
            }
            // A working setup clears any older failure
            // cooldown; only a later pre-connect failure
            // starts a new one.
            peer.lastFailureAtMs = 0L
            peer.expandedRetryArmedAtMs = 0L
            peer.failureNoticeArm = null
            peer.pendingMediaNoticeKind = null
            peer.timeoutJob?.cancel()
            listOfNotNull(peer.latestPresence, peer.latestRead)
        }
        publishState(canonical)
        noteEvent(canonical, "Direct connection succeeded")
        recorder.recordEvent(
            if (recovered) "direct-recovered" else "direct-connected",
            "reason=" + if (recovered) {
                "ice-recovered-zero-sms"
            } else {
                "channel-open"
            } + diagnosticSummary(canonical),
        )
        val channel = synchronized(lock) { peerStates[canonical]?.channel }
        if (channel != null) {
            resync.forEach { packet ->
                if (sendOnChannel(channel, packet)) {
                    stampOutboundPacket(canonical)
                    smsCounter?.recordDirectExtraCarried()
                }
            }
        }
        touchIdle(canonical)
        armKeepalive(canonical)
        // Warm-connection foreground service: keeps the
        // process alive screen-off / after a recents
        // swipe for the idle window. Stopped in
        // closePeer when the last peer closes.
        DirectConnectionService.start(context)
    }

    internal fun sendOnChannel(channel: DataChannel, packet: ByteArray): Boolean =
        runCatching {
            channel.state() == DataChannel.State.OPEN &&
                channel.send(DataChannel.Buffer(ByteBuffer.wrap(packet), true))
        }.getOrDefault(false)

    internal companion object {
        const val CHANNEL_LABEL = "relay-extras"
        const val CHANNEL_PROTOCOL = "relay-extras-v1"

        // Public STUN only; no TURN relay in this slice. The
        // STUN service sees the requesting IP, and the contact
        // learns the resulting candidate address.
        const val STUN_URL = "stun:stun.cloudflare.com:3478"
        const val SDP_TIMEOUT_MS = 5_000L
        const val DISCONNECT_GRACE_MS = 5_000L
    }
}
