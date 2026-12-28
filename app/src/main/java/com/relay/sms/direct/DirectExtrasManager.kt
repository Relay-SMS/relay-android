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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import timber.log.Timber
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
    @ApplicationContext private val context: Context,
    @ApplicationScope private val appScope: CoroutineScope,
    private val settings: SettingsRepository,
    private val peers: E2ePeerRepository,
    private val sendManager: dagger.Lazy<E2eSendManager>,
    private val handshakeHandler: dagger.Lazy<E2eHandshakeHandler>,
    private val blockedRepo: BlockedNumberRepository,
    private val smsCounter: EncryptedSmsCounter?,
    private val recorder: E2eFailureRecorder,
) {
    private class PeerState {
        var connection: PeerConnection? = null
        var channel: DataChannel? = null
        var state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED
        var sessionId: Long = 0L
        var initiator: Boolean = false
        var lastFailureAtMs: Long = 0L
        var connectedAtMs: Long = 0L
        var latestPresence: ByteArray? = null
        var latestRead: ByteArray? = null
        var timeoutJob: Job? = null
        var idleJob: Job? = null
        var gathering: CompletableDeferred<Unit>? = null
    }

    private val lock = Any()
    private val peerStates = mutableMapOf<String, PeerState>()
    private val capableCache = mutableMapOf<String, Boolean>()
    private val random = SecureRandom()

    private val _states = MutableStateFlow<Map<String, DirectExtrasPolicy.ConnectionState>>(
        emptyMap(),
    )

    /** Connection state by canonical peer address, for the thread indicator. */
    val states: StateFlow<Map<String, DirectExtrasPolicy.ConnectionState>> =
        _states.asStateFlow()

    @Volatile
    private var factory: PeerConnectionFactory? = null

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
        val signal = DirectSignalCodec.decode(payload) ?: return
        val appSettings = settings.state.value
        if (!appSettings.encryption.directExtras ||
            appSettings.mode == DeviceMode.CLIENT ||
            appSettings.sending.carrierSafeMode
        ) {
            return
        }
        if (runCatching { blockedRepo.isBlocked(canonical) }.getOrDefault(true)) return
        synchronized(lock) { capableCache[canonical] = true }
        when (signal.kind) {
            DirectSignalCodec.Kind.OFFER -> onOffer(canonical, signal, subId)
            DirectSignalCodec.Kind.ANSWER -> onAnswer(canonical, signal)
        }
    }

    private fun maybeAttempt(canonical: String, subId: Int, capable: Boolean?) {
        appScope.launch {
            val isCapable = capable ?: refreshCapability(canonical)
            if (!isCapable) return@launch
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
            if (!due) return@launch
            if (runCatching { blockedRepo.isBlocked(canonical) }.getOrDefault(true)) {
                return@launch
            }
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

    private fun createConnection(canonical: String): PeerConnection? {
        val peerFactory = ensureFactory() ?: return null
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer(STUN_URL)),
        ).apply {
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            keyType = PeerConnection.KeyType.ECDSA
        }
        return runCatching {
            peerFactory.createPeerConnection(config, observer(canonical))
        }.onFailure {
            recorder.record("direct-factory", it)
        }.getOrNull()
    }

    private fun ensureFactory(): PeerConnectionFactory? {
        factory?.let { return it }
        return synchronized(lock) {
            factory ?: runCatching {
                // Preflight: the native library looks its JNI glue up by
                // class name in JNI_OnLoad and aborts the whole process
                // (uncatchable SIGABRT) if R8 renamed it. Resolve the
                // names here first so a keep-rule regression degrades to
                // no direct extras instead of crashing the app. The
                // string literals are deliberate: R8 does not rewrite
                // Class.forName names, which is exactly the point.
                Class.forName("livekit.org.jni_zero.JniZero")
                Class.forName("livekit.org.webrtc.PeerConnectionFactory")
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .createInitializationOptions(),
                )
                PeerConnectionFactory.builder()
                    .setOptions(
                        PeerConnectionFactory.Options().apply {
                            disableNetworkMonitor = false
                        },
                    )
                    .createPeerConnectionFactory()
            }.onFailure {
                recorder.record("direct-native-load", it)
                Timber.w(it, "Direct extras native library unavailable")
            }.getOrNull()?.also { factory = it }
        }
    }

    private fun observer(canonical: String): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.FAILED ->
                        fail(canonical, "ice failed")
                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        appScope.launch {
                            delay(DISCONNECT_GRACE_MS)
                            if (!isConnected(canonical)) {
                                fail(canonical, "ice disconnected")
                            }
                        }
                    else -> Unit
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    synchronized(lock) { peerStates[canonical]?.gathering }
                        ?.complete(Unit)
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) = Unit

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

            override fun onAddStream(stream: MediaStream?) = Unit

            override fun onRemoveStream(stream: MediaStream?) = Unit

            override fun onDataChannel(channel: DataChannel?) {
                if (channel == null) return
                synchronized(lock) {
                    peerStates[canonical]?.channel = channel
                }
                observeChannel(canonical, channel)
            }

            override fun onRenegotiationNeeded() = Unit

            override fun onAddTrack(
                receiver: RtpReceiver?,
                streams: Array<out MediaStream>?,
            ) = Unit
        }

    private fun observeChannel(canonical: String, channel: DataChannel) {
        runCatching {
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(amount: Long) = Unit

                override fun onStateChange() {
                    when (runCatching { channel.state() }.getOrNull()) {
                        DataChannel.State.OPEN -> onChannelOpen(canonical)
                        DataChannel.State.CLOSED -> {
                            if (!isConnected(canonical)) {
                                closePeer(canonical, "channel closed")
                            }
                        }
                        else -> Unit
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer?) {
                    val data = buffer?.data ?: return
                    val bytes = ByteArray(data.remaining()).also { data.get(it) }
                    if (!DirectExtrasPolicy.isDirectPacket(bytes)) return
                    touchIdle(canonical)
                    appScope.launch {
                        runCatching {
                            handshakeHandler.get().handleDataSms(canonical, bytes, -1)
                        }.onFailure {
                            recorder.record("direct-packet", it)
                        }
                    }
                }
            })
        }
    }

    private fun onChannelOpen(canonical: String) {
        val resync = synchronized(lock) {
            val peer = peerStates[canonical] ?: return
            peer.state = DirectExtrasPolicy.ConnectionState.CONNECTED
            peer.connectedAtMs = System.currentTimeMillis()
            peer.timeoutJob?.cancel()
            listOfNotNull(peer.latestPresence, peer.latestRead)
        }
        publishState(canonical)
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

    private fun cacheLatest(peer: PeerState, packet: ByteArray) {
        when (packet.getOrNull(5)) {
            0x06.toByte() -> peer.latestPresence = packet.copyOf()
            0x07.toByte() -> peer.latestRead = packet.copyOf()
        }
    }

    private suspend fun awaitGathering(canonical: String) {
        val deferred = CompletableDeferred<Unit>()
        synchronized(lock) { peerStates[canonical]?.gathering = deferred }
        withTimeoutOrNull(DirectExtrasPolicy.GATHER_TIMEOUT_MS) { deferred.await() }
    }

    private suspend fun createDescription(
        connection: PeerConnection,
        answer: Boolean,
    ): SessionDescription? {
        val deferred = CompletableDeferred<SessionDescription?>()
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) {
                deferred.complete(description)
            }

            override fun onSetSuccess() = Unit

            override fun onCreateFailure(error: String?) {
                deferred.complete(null)
            }

            override fun onSetFailure(error: String?) = Unit
        }
        val constraints = MediaConstraints().apply {
            mandatory.add(
                MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"),
            )
            mandatory.add(
                MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"),
            )
        }
        runCatching {
            if (answer) {
                connection.createAnswer(observer, constraints)
            } else {
                connection.createOffer(observer, constraints)
            }
        }.onFailure { deferred.complete(null) }
        return withTimeoutOrNull(SDP_TIMEOUT_MS) { deferred.await() }
    }

    private suspend fun setLocal(
        connection: PeerConnection,
        description: SessionDescription,
    ): Boolean = setDescription(connection, description, local = true)

    private suspend fun setRemote(
        connection: PeerConnection,
        description: SessionDescription,
    ): Boolean = setDescription(connection, description, local = false)

    private suspend fun setDescription(
        connection: PeerConnection,
        description: SessionDescription,
        local: Boolean,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val observer = object : SdpObserver {
            override fun onCreateSuccess(created: SessionDescription?) = Unit

            override fun onSetSuccess() {
                deferred.complete(true)
            }

            override fun onCreateFailure(error: String?) = Unit

            override fun onSetFailure(error: String?) {
                deferred.complete(false)
            }
        }
        runCatching {
            if (local) {
                connection.setLocalDescription(observer, description)
            } else {
                connection.setRemoteDescription(observer, description)
            }
        }.onFailure { deferred.complete(false) }
        return withTimeoutOrNull(SDP_TIMEOUT_MS) { deferred.await() } == true
    }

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

    private fun touchIdle(canonical: String) {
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

    private fun fail(canonical: String, reason: String) {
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
        recorder.recordEvent("direct-failed", "peer=$canonical reason=$reason")
    }

    private fun closeAll(reason: String) {
        val addresses = synchronized(lock) { peerStates.keys.toList() }
        addresses.forEach { closePeer(it, reason) }
    }

    private fun closePeer(canonical: String, reason: String, failed: Boolean = false) {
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
        recorder.recordEvent(
            if (failed) "direct-failed" else "direct-closed",
            "peer=$canonical reason=$reason",
        )
    }

    private fun publishState(canonical: String) {
        val state = synchronized(lock) {
            peerStates[canonical]?.state
                ?: DirectExtrasPolicy.ConnectionState.DISCONNECTED
        }
        _states.update { it + (canonical to state) }
    }

    private companion object {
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
