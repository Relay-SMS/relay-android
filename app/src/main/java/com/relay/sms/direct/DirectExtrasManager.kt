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
 * presence, and read packets only. Messages and media never
 * enter this class.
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
    private val peers: E2ePeerRepository,
    private val sendManager: dagger.Lazy<E2eSendManager>,
    internal val handshakeHandler: dagger.Lazy<E2eHandshakeHandler>,
    private val blockedRepo: BlockedNumberRepository,
    private val smsCounter: EncryptedSmsCounter?,
    internal val recorder: E2eFailureRecorder,
) {
    /** Plain diagnostic snapshot for the Details panel bottom. */
    data class DiagnosticStatus(
        val state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED,
        val peerCapable: Boolean? = null,
        val directEnabled: Boolean = true,
        val smsFallbackEnabled: Boolean = false,
        val clientMode: Boolean = false,
        val carrierSafeMode: Boolean = false,
        val lastRoute: DirectExtrasPolicy.Route? = null,
        val lastEvent: String = "No direct attempt yet",
        val lastEventAtMs: Long = 0L,
        val lastError: String? = null,
        val lastErrorAtMs: Long = 0L,
        val retryAfterMs: Long = 0L,
    )

    internal class PeerState {
        var connection: PeerConnection? = null
        var channel: DataChannel? = null
        var state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED
        var sessionId: Long = 0L
        var initiator: Boolean = false
        var lastFailureAtMs: Long = 0L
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
        var gathering: CompletableDeferred<Unit>? = null
    }

    internal val lock = Any()
    internal val peerStates = mutableMapOf<String, PeerState>()
    internal val capableCache = mutableMapOf<String, Boolean>()
    private val random = SecureRandom()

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
    }

    /**
     * Routes one 1:1 extras packet. DIRECT means the packet
     * was handed to the data channel; SMS_FALLBACK means the
     * caller sends it by data SMS as today; PAUSED means the
     * caller treats it as sent (dedupe/coalescing advance)
     * but nothing leaves the phone until direct connects, at
     * which point the latest presence/read state resyncs.
     */
    fun route(address: String, packet: ByteArray, subId: Int): DirectExtrasPolicy.Route {
        val canonical = address.canonicalPhone()
        if (canonical.isEmpty() || !DirectExtrasPolicy.isDirectPacket(packet)) {
            return DirectExtrasPolicy.Route.SMS_FALLBACK
        }
        val encryption = settings.state.value.encryption
        val peer = synchronized(lock) {
            peerStates.getOrPut(canonical) { PeerState() }.also {
                cacheLatest(it, packet)
            }
        }
        val capable = synchronized(lock) { capableCache[canonical] }
        val connected = synchronized(lock) {
            peer.state == DirectExtrasPolicy.ConnectionState.CONNECTED &&
                peer.channel?.state() == DataChannel.State.OPEN
        }
        if (connected && encryption.directExtras &&
            settings.state.value.mode != DeviceMode.CLIENT
        ) {
            val channel = synchronized(lock) { peer.channel }
            if (channel != null && sendOnChannel(channel, packet)) {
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
            peerCapable = capable == true,
        )
        if (route == DirectExtrasPolicy.Route.PAUSED) {
            smsCounter?.recordFallbackExtraSuppressed()
        }
        noteRoute(
            canonical,
            route,
            when (route) {
                DirectExtrasPolicy.Route.PAUSED ->
                    "Extra paused: direct is not connected and SMS fallback is off"
                DirectExtrasPolicy.Route.SMS_FALLBACK ->
                    "Extra sent by SMS fallback"
                DirectExtrasPolicy.Route.DIRECT -> "Extra sent directly"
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

    private fun maybeAttempt(canonical: String, subId: Int, capable: Boolean?) {
        appScope.launch {
            val isCapable = capable ?: refreshCapability(canonical)
            if (!isCapable) {
                noteEvent(
                    canonical,
                    "No direct attempt: peer has not declared direct support",
                    error = true,
                )
                return@launch
            }
            val peer = synchronized(lock) {
                peerStates.getOrPut(canonical) { PeerState() }
            }
            val due = synchronized(lock) {
                DirectExtrasPolicy.attemptDue(
                    directEnabled = settings.state.value.encryption.directExtras,
                    peerCapable = true,
                    state = peer.state,
                    lastAttemptAtMs = peer.lastFailureAtMs,
                    nowMs = System.currentTimeMillis(),
                )
            }
            if (!due) {
                val state = synchronized(lock) { peer.state }
                if (state == DirectExtrasPolicy.ConnectionState.FAILED) {
                    noteEvent(
                        canonical,
                        "Direct retry waiting for the failure cooldown",
                        error = true,
                    )
                }
                return@launch
            }
            if (runCatching { blockedRepo.isBlocked(canonical) }.getOrDefault(true)) {
                noteEvent(canonical, "No direct attempt: peer is blocked", error = true)
                return@launch
            }
            noteEvent(canonical, "Starting direct connection")
            startOffer(canonical, subId)
        }
    }

    private suspend fun refreshCapability(canonical: String): Boolean {
        val capable = runCatching {
            peers.laterCapabilityFlags(canonical).webrtcExtrasCapable
        }.getOrDefault(false)
        synchronized(lock) { capableCache[canonical] = capable }
        return capable
    }

    private suspend fun startOffer(canonical: String, subId: Int) {
        val sessionId = random.nextLong()
        val connection = createConnection(canonical) ?: run {
            markFailure(canonical, "factory unavailable")
            return
        }
        val peer = synchronized(lock) {
            peerStates.getOrPut(canonical) { PeerState() }.also {
                it.connection = connection
                it.sessionId = sessionId
                it.initiator = true
                it.state = DirectExtrasPolicy.ConnectionState.CONNECTING
            }
        }
        publishState(canonical)
        val channel = runCatching {
            connection.createDataChannel(
                CHANNEL_LABEL,
                DataChannel.Init().apply {
                    ordered = true
                    protocol = CHANNEL_PROTOCOL
                },
            )
        }.getOrNull()
        if (channel == null) {
            fail(canonical, "data channel create failed")
            return
        }
        synchronized(lock) { peer.channel = channel }
        observeChannel(canonical, channel)
        armTimeout(canonical)
        val offer = createDescription(connection, answer = false)
        if (offer == null || !setLocal(connection, offer)) {
            fail(canonical, "offer create failed")
            return
        }
        awaitGathering(canonical)
        val localSdp = runCatching { connection.localDescription?.description }.getOrNull()
        val signal = localSdp?.let {
            DirectSignalCodec.fromSdp(DirectSignalCodec.Kind.OFFER, sessionId, it)
        }
        if (signal == null) {
            fail(canonical, "offer had no usable candidates")
            return
        }
        val outcome = sendManager.get().sendWebRtcSignal(
            canonical,
            DirectSignalCodec.encode(signal),
            subId,
        )
        if (outcome !is com.relay.sms.core.result.Outcome.Success) {
            fail(canonical, "offer signaling send refused")
        } else {
            noteEvent(canonical, "Direct offer sent by encrypted SMS")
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
                state == DirectExtrasPolicy.ConnectionState.CONNECTED -> return
                existingSession == signal.sessionId -> return
                state == DirectExtrasPolicy.ConnectionState.CONNECTING && initiator -> {
                    if (DirectExtrasPolicy.localOfferWins(existingSession, signal.sessionId)) {
                        return
                    }
                    closePeer(canonical, "glare lost")
                }
                state == DirectExtrasPolicy.ConnectionState.CONNECTING -> return
            }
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
            }
        }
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
        val answerSignal = localSdp?.let {
            DirectSignalCodec.fromSdp(
                DirectSignalCodec.Kind.ANSWER,
                signal.sessionId,
                it,
            )
        }
        if (answerSignal == null) {
            fail(canonical, "answer had no usable candidates")
            return
        }
        val outcome = sendManager.get().sendWebRtcSignal(
            canonical,
            DirectSignalCodec.encode(answerSignal),
            subId,
        )
        if (outcome !is com.relay.sms.core.result.Outcome.Success) {
            fail(canonical, "answer signaling send refused")
        } else {
            noteEvent(canonical, "Direct answer sent by encrypted SMS")
        }
    }

    private suspend fun onAnswer(canonical: String, signal: DirectSignalCodec.Signal) {
        val peer = synchronized(lock) { peerStates[canonical] } ?: return
        val matches = synchronized(lock) {
            peer.initiator &&
                peer.sessionId == signal.sessionId &&
                peer.state == DirectExtrasPolicy.ConnectionState.CONNECTING
        }
        if (!matches) return
        val connection = synchronized(lock) { peer.connection } ?: return
        val remote = SessionDescription(
            SessionDescription.Type.ANSWER,
            DirectSignalCodec.toSdp(signal),
        )
        if (!setRemote(connection, remote)) {
            fail(canonical, "remote answer rejected")
        }
    }

    internal fun onChannelOpen(canonical: String) {
        val resync = synchronized(lock) {
            val peer = peerStates[canonical] ?: return
            peer.state = DirectExtrasPolicy.ConnectionState.CONNECTED
            peer.connectedAtMs = System.currentTimeMillis()
            peer.timeoutJob?.cancel()
            listOfNotNull(peer.latestPresence, peer.latestRead)
        }
        publishState(canonical)
        noteEvent(canonical, "Direct connection succeeded")
        recorder.recordEvent("direct-connected", "peer=$canonical")
        val channel = synchronized(lock) { peerStates[canonical]?.channel }
        if (channel != null) {
            resync.forEach { packet ->
                if (sendOnChannel(channel, packet)) {
                    smsCounter?.recordDirectExtraCarried()
                }
            }
        }
        touchIdle(canonical)
    }

    private fun sendOnChannel(channel: DataChannel, packet: ByteArray): Boolean =
        runCatching {
            channel.state() == DataChannel.State.OPEN &&
                channel.send(DataChannel.Buffer(ByteBuffer.wrap(packet), true))
        }.getOrDefault(false)

    private fun armTimeout(canonical: String) {
        val job = appScope.launch {
            delay(DirectExtrasPolicy.CONNECT_TIMEOUT_MS)
            val stillConnecting = synchronized(lock) {
                peerStates[canonical]?.state ==
                    DirectExtrasPolicy.ConnectionState.CONNECTING
            }
            if (stillConnecting) fail(canonical, "connect timeout")
        }
        synchronized(lock) { peerStates[canonical]?.timeoutJob = job }
    }

    internal fun touchIdle(canonical: String) {
        val job = appScope.launch {
            delay(DirectExtrasPolicy.IDLE_TEARDOWN_MS)
            closePeer(canonical, "idle")
        }
        synchronized(lock) {
            peerStates[canonical]?.let {
                it.idleJob?.cancel()
                it.idleJob = job
            }
        }
    }

    internal fun fail(canonical: String, reason: String) {
        closePeer(canonical, reason, failed = true)
    }

    private fun markFailure(canonical: String, reason: String) {
        synchronized(lock) {
            peerStates.getOrPut(canonical) { PeerState() }.also {
                it.state = DirectExtrasPolicy.ConnectionState.FAILED
                it.lastFailureAtMs = System.currentTimeMillis()
            }
        }
        publishState(canonical)
        noteEvent(canonical, "Direct connection failed: $reason", error = true)
        recorder.recordEvent("direct-failed", "peer=$canonical reason=$reason")
    }

    private fun closeAll(reason: String) {
        val addresses = synchronized(lock) { peerStates.keys.toList() }
        addresses.forEach { closePeer(it, reason) }
    }

    internal fun closePeer(canonical: String, reason: String, failed: Boolean = false) {
        val closing = synchronized(lock) {
            val peer = peerStates[canonical] ?: return
            val channel = peer.channel
            val connection = peer.connection
            val connectedAt = peer.connectedAtMs
            peer.channel = null
            peer.connection = null
            peer.connectedAtMs = 0L
            peer.timeoutJob?.cancel()
            peer.idleJob?.cancel()
            peer.state = if (failed) {
                peer.lastFailureAtMs = System.currentTimeMillis()
                DirectExtrasPolicy.ConnectionState.FAILED
            } else {
                DirectExtrasPolicy.ConnectionState.DISCONNECTED
            }
            Triple(channel, connection, connectedAt)
        }
        if (closing.third > 0L) {
            smsCounter?.recordDirectConnectedDuration(
                System.currentTimeMillis() - closing.third,
            )
        }
        runCatching { closing.first?.close() }
        runCatching { closing.first?.dispose() }
        runCatching { closing.second?.close() }
        runCatching { closing.second?.dispose() }
        publishState(canonical)
        noteEvent(
            canonical,
            if (failed) {
                "Direct connection failed: $reason"
            } else {
                "Direct connection closed: $reason"
            },
            error = failed,
        )
        recorder.recordEvent(
            if (failed) "direct-failed" else "direct-closed",
            "peer=$canonical reason=$reason",
        )
    }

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
