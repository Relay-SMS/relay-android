/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.domain.settings.DeviceMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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

internal fun DirectExtrasManager.createConnection(canonical: String): PeerConnection? {
    val peerFactory = ensureFactory() ?: return null
    val config = PeerConnection.RTCConfiguration(
        listOf(PeerConnection.IceServer(DirectExtrasManager.STUN_URL)),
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

internal fun DirectExtrasManager.ensureFactory(): PeerConnectionFactory? {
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

/**
 * Resets the per-attempt diagnostic fields at offer/answer
 * start and stamps the network the attempt runs on, so a
 * later network switch does not rewrite what was tried.
 * The previous attempt's readout survives until this runs,
 * which is what makes a failed attempt inspectable.
 */
internal fun DirectExtrasManager.beginAttemptDiagnostics(canonical: String) {
    synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }.also {
            it.attemptNetwork = currentNetworkLabel()
            it.attemptAppState = appForegroundLabel()
            it.connectedNetwork = null
            it.connectedAppState = null
            it.iceTransitions.clear()
            it.lastIceDisconnectedMs = 0L
            it.attemptStartedAtMs = System.currentTimeMillis()
            it.offerSentAtMs = 0L
            it.offerReceivedAtMs = 0L
            it.answerSentAtMs = 0L
            it.answerReceivedAtMs = 0L
            it.signalResentAtMs = 0L
            it.localCandidatesSent = null
            it.gatheredCandidates.clear()
            it.remoteCandidates = null
            it.iceState = null
            it.iceGatheringState = null
            it.signalingState = null
            it.connectionState = null
            it.channelState = null
            it.selectedPair = null
            it.lastIceError = null
            it.lastIceErrorAtMs = 0L
            it.lastPingSentAtMs = 0L
            it.lastPongAtMs = 0L
            it.pingsSent = 0
            it.pongsReceived = 0
            it.lastPresenceHeartbeatAtMs = 0L
            it.presenceHeartbeatsSent = 0
            it.tunnelCandidate = null
            it.lastError = null
            it.lastErrorAtMs = 0L
        }
    }
    publishState(canonical)
}

/** Mutates one peer's diagnostic fields, then republishes. */
internal fun DirectExtrasManager.updateDiagnostics(
    canonical: String,
    update: (DirectExtrasManager.PeerState) -> Unit,
) {
    synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }
            .also(update)
    }
    publishState(canonical)
}

/** Candidate counts/types from a compact signal; no addresses. */
internal fun DirectExtrasManager.signalCandidateSummary(
    signal: DirectSignalCodec.Signal,
): String = DirectExtrasPolicy.candidateSummary(
    signal.candidates.map {
        it.type.sdpName to it.address.contains(':')
    },
)

/**
 * This phone's VPN tunnel IPv4 address when a tunnel is
 * the default route, else null — the host address
 * candidate selection sends first. Fail-soft: a provider
 * quirk degrades to no preference, never a failed setup.
 */
internal fun DirectExtrasManager.currentTunnelIp(): String? =
    runCatching { vpnAddressProvider?.currentTunnelIpv4() }.getOrNull()

/**
 * Advanced-log label for the tunnel host candidate in
 * [signal]: "none" (no tunnel was the default route),
 * "not-gathered" (tunnel up, libwebrtc gathered no host
 * candidate on it), "gathered-not-sent" (selection still
 * left it out — budget/cap), or "sent". Never the
 * address itself.
 */
internal fun tunnelCandidateLabel(
    tunnelIp: String?,
    signal: DirectSignalCodec.Signal,
): String = when {
    tunnelIp == null -> "none"
    signal.preferredHostSent -> "sent"
    signal.preferredHostGathered -> "gathered-not-sent"
    else -> "not-gathered"
}

/**
 * Current network label ("Wi-Fi + VPN", "Mobile data", …)
 * from the active network's transports. ACCESS_NETWORK_STATE
 * is already declared for linked devices; a missing manager
 * or permission quirk degrades to "Unknown", never a crash.
 */
internal fun DirectExtrasManager.currentNetworkLabel(): String = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
        as? ConnectivityManager ?: return "Unknown"
    val active = manager.activeNetwork
    if (active != null) {
        val capabilities = manager.getNetworkCapabilities(active)
            ?: return "Unknown"
        return networkLabelFor(capabilities, active = true)
    }
    // No active/default network, but a transport may still
    // exist (cellular attached with data off, or a network
    // Android has not made default): name it instead of a
    // bare "No network", which read as a classification bug
    // next to a live LTE indicator (Kristin, 2026-12-28).
    // If the app is denied network access entirely, Android
    // shows no networks here and this stays "No network".
    val present = manager.allNetworks.firstNotNullOfOrNull { network ->
        manager.getNetworkCapabilities(network)?.takeIf { capabilities ->
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR,
                ) ||
                capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET,
                )
        }
    } ?: return "No network"
    networkLabelFor(present, active = false)
}.getOrDefault("Unknown")

/** Label for one network's capabilities; see [currentNetworkLabel]. */
private fun networkLabelFor(
    capabilities: NetworkCapabilities,
    active: Boolean,
): String = DirectExtrasPolicy.networkLabel(
    hasNetwork = true,
    wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    cellular = capabilities.hasTransport(
        NetworkCapabilities.TRANSPORT_CELLULAR,
    ),
    ethernet = capabilities.hasTransport(
        NetworkCapabilities.TRANSPORT_ETHERNET,
    ),
    vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    active = active,
    internet = capabilities.hasCapability(
        NetworkCapabilities.NET_CAPABILITY_INTERNET,
    ),
    validated = capabilities.hasCapability(
        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
    ),
)

/**
 * "foreground"/"background" for the advanced log: a
 * consent loss while backgrounded points at process
 * freeze/kill, one in the foreground at the path/VPN.
 */
internal fun DirectExtrasManager.appForegroundLabel(): String = runCatching {
    if (ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(Lifecycle.State.STARTED)
    ) {
        "foreground"
    } else {
        "background"
    }
}.getOrDefault("unknown")

/**
 * Seconds since this process started. A small value on
 * a drop entry means the process restarted around the
 * connection, which no in-process state can survive.
 */
internal fun DirectExtrasManager.processAgeSec(): Long = runCatching {
    maxOf(
        0L,
        (
            SystemClock.elapsedRealtime() -
                Process.getStartElapsedRealtime()
            ) / 1000L,
    )
}.getOrDefault(-1L)

/** Stamps an outbound data-channel packet for the log. */
internal fun DirectExtrasManager.stampOutboundPacket(canonical: String) {
    synchronized(lock) {
        peerStates[canonical]?.lastOutboundPacketAtMs =
            System.currentTimeMillis()
    }
}

/**
 * One-line attempt summary for the advanced log, so a
 * shared log names where the attempt stopped and why a
 * connection dropped (lifetime, ICE timeline, network
 * and app state at attempt/connect/drop, last packet
 * ages both ways, process age, backoff) without phone
 * numbers or IP addresses: candidate lines are
 * counts/types only and no peer address is included.
 */
internal fun DirectExtrasManager.diagnosticSummary(canonical: String): String {
    val peer = synchronized(lock) { peerStates[canonical] } ?: return ""
    if (peer.attemptStartedAtMs <= 0L) return ""
    val now = System.currentTimeMillis()
    fun yesNo(ms: Long): String = if (ms > 0L) "yes" else "no"
    fun age(stampMs: Long): String =
        DirectExtrasPolicy.ageSec(now, stampMs)?.toString() ?: "none"
    val retryInSec = when {
        peer.state ==
            DirectExtrasPolicy.ConnectionState.FAILED &&
            peer.lastFailureAtMs > 0L -> maxOf(
            0L,
            (
                peer.lastFailureAtMs +
                    DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS - now
                ) / 1000L,
        )
        peer.lastAttemptStartedAtMs > 0L -> maxOf(
            0L,
            (
                peer.lastAttemptStartedAtMs +
                    DirectExtrasPolicy.unstableBackoffMs(
                        peer.unstableStreak,
                    ) - now
                ) / 1000L,
        )
        else -> 0L
    }
    return " role=${if (peer.initiator) "initiator" else "responder"}" +
        " networkAtAttempt=${peer.attemptNetwork ?: "unknown"}" +
        " networkAtConnect=${peer.connectedNetwork ?: "none"}" +
        " networkNow=${currentNetworkLabel()}" +
        " appAtAttempt=${peer.attemptAppState ?: "unknown"}" +
        " appAtConnect=${peer.connectedAppState ?: "none"}" +
        " appNow=${appForegroundLabel()}" +
        " processAgeSec=${processAgeSec()}" +
        " attemptAgeSec=${age(peer.attemptStartedAtMs)}" +
        " offerSent=${yesNo(peer.offerSentAtMs)}" +
        " offerReceived=${yesNo(peer.offerReceivedAtMs)}" +
        " answerSent=${yesNo(peer.answerSentAtMs)}" +
        " answerReceived=${yesNo(peer.answerReceivedAtMs)}" +
        " localSent=[${peer.localCandidatesSent ?: "none"}]" +
        " remote=[${peer.remoteCandidates ?: "none"}]" +
        " ice=${peer.iceState ?: "none"}" +
        " iceTransitions=[" +
        peer.iceTransitions.joinToString(",").ifEmpty { "none" } +
        "]" +
        " gathering=${peer.iceGatheringState ?: "none"}" +
        " signaling=${peer.signalingState ?: "none"}" +
        " connection=${peer.connectionState ?: "none"}" +
        " channel=${peer.channelState ?: "none"}" +
        " pair=${peer.selectedPair ?: "none"}" +
        " iceError=${peer.lastIceError ?: "none"}" +
        " iceErrorAgeSec=${age(peer.lastIceErrorAtMs)}" +
        " iceDisconnectedAgeSec=${age(peer.iceDisconnectedAtMs)}" +
        " lastIceDisconnectedSec=" +
        if (peer.lastIceDisconnectedMs > 0L) {
            (peer.lastIceDisconnectedMs / 1000L).toString()
        } else {
            "none"
        } +
        " connectedAgeSec=${age(peer.connectedAtMs)}" +
        " lifetimeSec=${peer.lastConnectionLifetimeMs / 1000L}" +
        " unstableStreak=${peer.unstableStreak}" +
        " expanded=${peer.lastSignalExpanded}" +
        " omittedCandidates=${peer.lastSignalOmittedCandidates}" +
        " tunnelCandidate=${peer.tunnelCandidate ?: "unknown"}" +
        " expandedRetryArmed=${peer.expandedRetryArmedAtMs > 0L}" +
        " nextAutomaticRetryInSec=$retryInSec" +
        " lastPacketAgeSec=${age(peer.lastPacketAtMs)}" +
        " lastOutboundAgeSec=${age(peer.lastOutboundPacketAtMs)}" +
        " presenceHeartbeats=${peer.presenceHeartbeatsSent}" +
        " keepalivePings=${peer.pingsSent}" +
        " keepalivePongs=${peer.pongsReceived}" +
        " lastPongAgeSec=${age(peer.lastPongAtMs)}"
}

internal fun DirectExtrasManager.observer(canonical: String): PeerConnection.Observer =
    object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {
            updateDiagnostics(canonical) {
                it.signalingState = state?.name?.lowercase()
            }
        }

        override fun onConnectionChange(
            state: PeerConnection.PeerConnectionState?,
        ) {
            updateDiagnostics(canonical) {
                it.connectionState = state?.name?.lowercase()
            }
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            updateDiagnostics(canonical) {
                it.iceState = state?.name?.lowercase()
                if (state != null) {
                    it.iceTransitions.add(
                        DirectExtrasPolicy.iceTransitionLabel(
                            state.name.lowercase(),
                            it.attemptStartedAtMs,
                            System.currentTimeMillis(),
                        ),
                    )
                    // Bounded: only the tail matters for
                    // consent-loss diagnosis.
                    while (it.iceTransitions.size > 12) {
                        it.iceTransitions.removeAt(0)
                    }
                }
            }
            when (state) {
                PeerConnection.IceConnectionState.FAILED ->
                    fail(canonical, "ice failed")
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    val established = synchronized(lock) {
                        peerStates[canonical]?.also {
                            if (it.iceDisconnectedAtMs <= 0L) {
                                it.iceDisconnectedAtMs =
                                    System.currentTimeMillis()
                            }
                        }?.state ==
                            DirectExtrasPolicy.ConnectionState.CONNECTED
                    }
                    if (established) {
                        // Keep the peer connection alive:
                        // minimizing/app-switching can freeze
                        // the process and starve ICE consent,
                        // and the same connection often
                        // recovers when the app returns to
                        // the foreground — zero SMS, unlike
                        // any restart or fresh setup, which
                        // both need a signaling exchange.
                        // Extras pause meanwhile (route()
                        // checks the stamp); the return-to-
                        // thread check replaces it only if
                        // it stays down. Idle teardown still
                        // bounds how long it is kept.
                        noteEvent(
                            canonical,
                            "Direct connection interrupted: ice " +
                                "disconnected (keeping connection " +
                                "for recovery)",
                        )
                        recorder.recordEvent(
                            "direct-disconnected",
                            "reason=ice-disconnected-established" +
                                diagnosticSummary(canonical),
                        )
                    } else {
                        appScope.launch {
                            delay(DirectExtrasManager.DISCONNECT_GRACE_MS)
                            if (!isConnected(canonical)) {
                                fail(canonical, "ice disconnected")
                            }
                        }
                    }
                }
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED,
                -> {
                    val recovered = synchronized(lock) {
                        peerStates[canonical]?.let {
                            val was = it.iceDisconnectedAtMs > 0L
                            if (was) {
                                it.lastIceDisconnectedMs =
                                    System.currentTimeMillis() -
                                    it.iceDisconnectedAtMs
                            }
                            it.iceDisconnectedAtMs = 0L
                            it.recoveryJob?.cancel()
                            was && it.state ==
                                DirectExtrasPolicy.ConnectionState.CONNECTED
                        } ?: false
                    }
                    if (recovered) {
                        noteEvent(
                            canonical,
                            "Direct connection recovered without " +
                                "new setup SMS",
                        )
                        onChannelOpen(canonical, recovered = true)
                    }
                }
                else -> Unit
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            updateDiagnostics(canonical) {
                it.iceGatheringState = state?.name?.lowercase()
            }
            if (state == PeerConnection.IceGatheringState.COMPLETE) {
                synchronized(lock) { peerStates[canonical]?.gathering }
                    ?.complete(Unit)
            }
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            // Type/family only; the address is never stored.
            val kind = candidate?.sdp?.let {
                DirectExtrasPolicy.candidateKindFromSdp(it)
            } ?: return
            updateDiagnostics(canonical) { it.gatheredCandidates.add(kind) }
        }

        override fun onIceCandidateError(
            event: livekit.org.webrtc.IceCandidateErrorEvent?,
        ) {
            // Typically 701 (STUN unreachable). Address/port
            // are deliberately omitted from the readout.
            val text = event?.errorText?.take(80).orEmpty()
            updateDiagnostics(canonical) {
                it.lastIceError = "code ${event?.errorCode}: $text"
                it.lastIceErrorAtMs = System.currentTimeMillis()
            }
        }

        override fun onSelectedCandidatePairChanged(
            event: livekit.org.webrtc.CandidatePairChangeEvent?,
        ) {
            val local = event?.local?.sdp?.let {
                DirectExtrasPolicy.candidateKindFromSdp(it)?.first
            }
            val remote = event?.remote?.sdp?.let {
                DirectExtrasPolicy.candidateKindFromSdp(it)?.first
            }
            if (local == null || remote == null) return
            updateDiagnostics(canonical) {
                it.selectedPair = "$local ↔ $remote"
            }
        }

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

internal fun DirectExtrasManager.observeChannel(canonical: String, channel: DataChannel) {
    runCatching {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(amount: Long) = Unit

            override fun onStateChange() {
                updateDiagnostics(canonical) {
                    it.channelState = runCatching { channel.state() }
                        .getOrNull()?.name?.lowercase()
                }
                when (runCatching { channel.state() }.getOrNull()) {
                    DataChannel.State.OPEN -> onChannelOpen(canonical)
                    DataChannel.State.CLOSED -> {
                        // Only a live channel closing is an
                        // event. After fail() closes the
                        // channel, this observer used to run
                        // closePeer again non-failed, flipping
                        // FAILED back to DISCONNECTED and
                        // hiding the cooldown/retry-after line
                        // (Kristin screenshot, 2026-12-28:
                        // Status Disconnected, no automatic
                        // retry line, last error a failure).
                        val state = synchronized(lock) {
                            peerStates[canonical]?.state
                        }
                        when (state) {
                            DirectExtrasPolicy.ConnectionState.CONNECTED ->
                                closePeer(
                                    canonical,
                                    "channel closed (peer closed Relay " +
                                        "or the network dropped)",
                                    failed = true,
                                )
                            DirectExtrasPolicy.ConnectionState.CONNECTING ->
                                fail(canonical, "channel closed")
                            else -> Unit
                        }
                    }
                    else -> Unit
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                val data = buffer?.data ?: return
                val bytes = ByteArray(data.remaining()).also { data.get(it) }
                if (!DirectExtrasPolicy.isDirectPacket(bytes)) return
                // Keepalive first, and deliberately apart
                // from real traffic: ping/pong must not
                // reset the idle teardown (two phones
                // pinging each other would keep a dead
                // thread's connection alive forever) and
                // must not stamp the real-packet age the
                // advanced log reads for silence.
                val pingSeq = DirectKeepaliveCodec.decodePing(bytes)
                if (pingSeq != null) {
                    val replyChannel = synchronized(lock) {
                        peerStates[canonical]?.channel
                    }
                    if (replyChannel != null) {
                        sendOnChannel(
                            replyChannel,
                            DirectKeepaliveCodec.encodePong(pingSeq),
                        )
                    }
                    return
                }
                if (DirectKeepaliveCodec.decodePong(bytes) != null) {
                    synchronized(lock) {
                        peerStates[canonical]?.also {
                            it.lastPongAtMs = System.currentTimeMillis()
                            it.pongsReceived++
                        }
                    }
                    return
                }
                // A presence heartbeat repeat refreshes the
                // peer's presence expiry through the handler
                // below, but must not reset idle teardown:
                // two phones left open in a thread would
                // otherwise keep the connection (and both
                // radios) alive indefinitely. A changed
                // presence packet is real activity and
                // touches idle like any other packet.
                val heartbeatRepeat = synchronized(lock) {
                    val peer = peerStates[canonical]
                    val repeat = peer != null &&
                        DirectHeartbeatPolicy.isPresenceHeartbeatRepeat(
                            peer.lastInboundPresence,
                            bytes,
                        )
                    if (bytes.size >= 6 &&
                        bytes[5] == 0x06.toByte()
                    ) {
                        peer?.lastInboundPresence = bytes.copyOf()
                    }
                    repeat
                }
                synchronized(lock) {
                    peerStates[canonical]?.lastPacketAtMs =
                        System.currentTimeMillis()
                }
                if (!heartbeatRepeat) touchIdle(canonical)
                val mutation = DirectMutationCodec.decodeMutation(bytes)
                val ackOpId = DirectMutationCodec.decodeAck(bytes)
                val directText = DirectTextCodec.decodeText(bytes)
                val textAckOpId = DirectTextCodec.decodeAck(bytes)
                val reaction = DirectReactionCodec.decodeReaction(bytes)
                val reactionAckOpId = DirectReactionCodec.decodeAck(bytes)
                val groupFragments = DirectGroupCodec.decodeGroupFragments(bytes)
                val groupAckOpId = DirectGroupCodec.decodeAck(bytes)
                when {
                    mutation != null -> appScope.launch {
                        // Apply first, ack only on success:
                        // the ack is the sender's proof it
                        // can skip the SMS fallback.
                        val applied = runCatching {
                            receiveManager?.get()?.onDirectMutation(
                                canonical,
                                mutation.payload,
                                mutation.isDelete,
                            ) == true
                        }.getOrDefault(false)
                        if (applied) {
                            val replyChannel = synchronized(lock) {
                                peerStates[canonical]?.channel
                            }
                            if (replyChannel != null) {
                                stampOutboundPacket(canonical)
                                runCatching {
                                    replyChannel.send(
                                        DataChannel.Buffer(
                                            java.nio.ByteBuffer.wrap(
                                                DirectMutationCodec
                                                    .encodeAck(mutation.opId),
                                            ),
                                            true,
                                        ),
                                    )
                                }
                            }
                            noteEvent(
                                canonical,
                                if (mutation.isDelete) {
                                    "Delete received directly and applied"
                                } else {
                                    "Edit received directly and applied"
                                },
                            )
                        }
                    }
                    ackOpId != null -> synchronized(lock) {
                        pendingMutationAcks.remove(ackOpId)
                    }?.complete(true)
                    directText != null -> appScope.launch {
                        // Insert first, ack only on the durable
                        // insert (or a dedupe hit): the ack is
                        // the sender's proof it can skip the
                        // SMS fallback and mark DELIVERED.
                        val inserted = runCatching {
                            receiveManager?.get()?.onDirectText(
                                canonical,
                                directText,
                            ) == true
                        }.getOrDefault(false)
                        if (inserted) {
                            val replyChannel = synchronized(lock) {
                                peerStates[canonical]?.channel
                            }
                            if (replyChannel != null) {
                                stampOutboundPacket(canonical)
                                runCatching {
                                    replyChannel.send(
                                        DataChannel.Buffer(
                                            java.nio.ByteBuffer.wrap(
                                                DirectTextCodec
                                                    .encodeAck(directText.opId),
                                            ),
                                            true,
                                        ),
                                    )
                                }
                            }
                            noteEvent(
                                canonical,
                                "Text received directly and stored",
                            )
                        }
                    }
                    textAckOpId != null -> synchronized(lock) {
                        pendingTextAcks.remove(textAckOpId)
                    }?.complete(true)
                    reaction != null -> appScope.launch {
                        // Fold first, ack only on success:
                        // the ack is the sender's proof it
                        // can skip the SMS fallback.
                        val applied = runCatching {
                            receiveManager?.get()?.onDirectReaction(
                                canonical,
                                reaction,
                            ) == true
                        }.getOrDefault(false)
                        if (applied) {
                            val replyChannel = synchronized(lock) {
                                peerStates[canonical]?.channel
                            }
                            if (replyChannel != null) {
                                stampOutboundPacket(canonical)
                                runCatching {
                                    replyChannel.send(
                                        DataChannel.Buffer(
                                            java.nio.ByteBuffer.wrap(
                                                DirectReactionCodec
                                                    .encodeAck(reaction.opId),
                                            ),
                                            true,
                                        ),
                                    )
                                }
                            }
                            noteEvent(
                                canonical,
                                "Reaction received directly and applied",
                            )
                        }
                    }
                    reactionAckOpId != null -> synchronized(lock) {
                        pendingReactionAcks.remove(reactionAckOpId)
                    }?.complete(true)
                    groupFragments != null -> appScope.launch {
                        // Reassemble + decrypt first, ack only
                        // on recovery: the ack is the sender's
                        // proof it can skip this member's SMS
                        // fragment set.
                        val applied = runCatching {
                            receiveManager?.get()?.onDirectGroupFragments(
                                canonical,
                                groupFragments,
                            ) == true
                        }.getOrDefault(false)
                        if (applied) {
                            val replyChannel = synchronized(lock) {
                                peerStates[canonical]?.channel
                            }
                            if (replyChannel != null) {
                                stampOutboundPacket(canonical)
                                runCatching {
                                    replyChannel.send(
                                        DataChannel.Buffer(
                                            java.nio.ByteBuffer.wrap(
                                                DirectGroupCodec
                                                    .encodeAck(groupFragments.opId),
                                            ),
                                            true,
                                        ),
                                    )
                                }
                            }
                            noteEvent(
                                canonical,
                                "Group message received directly and applied",
                            )
                        }
                    }
                    groupAckOpId != null -> synchronized(lock) {
                        pendingGroupAcks.remove(groupAckOpId)
                    }?.complete(true)
                    DirectMediaCodec.isMediaPacket(bytes) ->
                        onMediaPacket(canonical, bytes)
                    else -> appScope.launch {
                        runCatching {
                            handshakeHandler.get()
                                .handleDataSms(canonical, bytes, -1)
                        }.onFailure {
                            recorder.record("direct-packet", it)
                        }
                    }
                }
            }
        })
    }
}

internal fun DirectExtrasManager.cacheLatest(peer: DirectExtrasManager.PeerState, packet: ByteArray) {
    when (packet.getOrNull(5)) {
        0x06.toByte() -> peer.latestPresence = packet.copyOf()
        0x07.toByte() -> peer.latestRead = packet.copyOf()
    }
}

internal suspend fun DirectExtrasManager.awaitGathering(canonical: String) {
    val deferred = CompletableDeferred<Unit>()
    synchronized(lock) { peerStates[canonical]?.gathering = deferred }
    withTimeoutOrNull(DirectExtrasPolicy.GATHER_TIMEOUT_MS) { deferred.await() }
}

internal suspend fun DirectExtrasManager.createDescription(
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
    return withTimeoutOrNull(DirectExtrasManager.SDP_TIMEOUT_MS) { deferred.await() }
}

internal suspend fun DirectExtrasManager.setLocal(
    connection: PeerConnection,
    description: SessionDescription,
): Boolean = setDescription(connection, description, local = true)

internal suspend fun DirectExtrasManager.setRemote(
    connection: PeerConnection,
    description: SessionDescription,
): Boolean = setDescription(connection, description, local = false)

internal suspend fun DirectExtrasManager.setDescription(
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
    return withTimeoutOrNull(DirectExtrasManager.SDP_TIMEOUT_MS) { deferred.await() } == true
}

internal fun DirectExtrasManager.noteRoute(
    canonical: String,
    route: DirectExtrasPolicy.Route,
    event: String,
) {
    synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }.lastRoute = route
    }
    noteEvent(canonical, event, error = route == DirectExtrasPolicy.Route.PAUSED)
}

internal fun DirectExtrasManager.noteEvent(canonical: String, event: String, error: Boolean = false) {
    val now = System.currentTimeMillis()
    synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }.also {
            it.lastEvent = event
            it.lastEventAtMs = now
            if (error) {
                it.lastError = event
                it.lastErrorAtMs = now
            }
        }
    }
    publishState(canonical)
}

internal fun DirectExtrasManager.publishState(canonical: String) {
    val appSettings = settings.state.value
    val snapshot = synchronized(lock) {
        val peer = peerStates[canonical]
        val state = peer?.state
            ?: DirectExtrasPolicy.ConnectionState.DISCONNECTED
        val retryAfter = when {
            peer == null -> 0L
            state == DirectExtrasPolicy.ConnectionState.FAILED &&
                peer.lastFailureAtMs > 0L ->
                peer.lastFailureAtMs + DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS
            state == DirectExtrasPolicy.ConnectionState.DISCONNECTED &&
                peer.lastAttemptStartedAtMs > 0L ->
                peer.lastAttemptStartedAtMs +
                    DirectExtrasPolicy.unstableBackoffMs(peer.unstableStreak)
            else -> 0L
        }
        state to DirectExtrasManager.DiagnosticStatus(
            state = state,
            peerCapable = capableCache[canonical],
            directEnabled = appSettings.encryption.directExtras,
            smsFallbackEnabled = appSettings.encryption.smsFallbackExtras,
            clientMode = appSettings.mode == DeviceMode.CLIENT,
            carrierSafeMode = appSettings.sending.carrierSafeMode,
            lastRoute = peer?.lastRoute,
            lastEvent = peer?.lastEvent ?: "No direct attempt yet",
            lastEventAtMs = peer?.lastEventAtMs ?: 0L,
            lastError = peer?.lastError,
            lastErrorAtMs = peer?.lastErrorAtMs ?: 0L,
            retryAfterMs = retryAfter,
            networkNow = currentNetworkLabel(),
            attemptRole = peer?.takeIf { it.attemptStartedAtMs > 0L }?.let {
                if (it.initiator) "Initiator" else "Responder"
            },
            attemptNetwork = peer?.attemptNetwork,
            attemptStartedAtMs = peer?.attemptStartedAtMs ?: 0L,
            offerSentAtMs = peer?.offerSentAtMs ?: 0L,
            offerReceivedAtMs = peer?.offerReceivedAtMs ?: 0L,
            answerSentAtMs = peer?.answerSentAtMs ?: 0L,
            answerReceivedAtMs = peer?.answerReceivedAtMs ?: 0L,
            signalResentAtMs = peer?.signalResentAtMs ?: 0L,
            localCandidatesSent = peer?.localCandidatesSent,
            localCandidatesGathered = peer?.gatheredCandidates
                ?.takeIf { it.isNotEmpty() }
                ?.let { DirectExtrasPolicy.candidateSummary(it) },
            remoteCandidates = peer?.remoteCandidates,
            iceState = peer?.iceState,
            iceGatheringState = peer?.iceGatheringState,
            signalingState = peer?.signalingState,
            connectionState = peer?.connectionState,
            channelState = peer?.channelState,
            selectedPair = peer?.selectedPair,
            lastIceError = peer?.lastIceError,
            lastIceErrorAtMs = peer?.lastIceErrorAtMs ?: 0L,
            lastConnectionLifetimeMs = peer?.lastConnectionLifetimeMs ?: 0L,
            unstableStreak = peer?.unstableStreak ?: 0,
        )
    }
    statesState.update { it + (canonical to snapshot.first) }
    diagnosticsState.update { it + (canonical to snapshot.second) }
}

internal fun DirectExtrasManager.maybeAttempt(
    canonical: String,
    subId: Int?,
    capable: Boolean?,
    manual: Boolean = false,
) {
    appScope.launch {
        // Refresh unless already proven capable: a cached
        // false from before the peer declared support (or
        // before the prewarm emission) must not stick for
        // the whole process, or direct never attempts and
        // extras keep pausing/SMS-ing on a stale verdict.
        val isCapable = capable == true || refreshCapability(canonical)
        if (!isCapable) {
            // No attempt will run for an incapable peer:
            // the armed pill is not owed and must not
            // linger onto a later attempt.
            synchronized(lock) {
                peerStates[canonical]?.failureNoticeArm = null
            }
            noteEvent(
                canonical,
                if (manual) {
                    "Manual direct retry refused: peer has not declared direct support"
                } else {
                    "No direct attempt: peer has not declared direct support"
                },
                error = true,
            )
            return@launch
        }
        val peer = synchronized(lock) {
            peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }
        }
        val due = synchronized(lock) {
            if (peer.attemptStarting) {
                false
            } else if (manual) {
                DirectExtrasPolicy.manualAttemptDue(
                    directEnabled = settings.state.value.encryption.directExtras,
                    peerCapable = true,
                    state = peer.state,
                    lastAttemptStartedAtMs = peer.lastAttemptStartedAtMs,
                    nowMs = System.currentTimeMillis(),
                )
            } else {
                val now = System.currentTimeMillis()
                automaticAttemptStartsMs.removeAll {
                    now - it >= DirectExtrasPolicy.AUTOMATIC_ATTEMPT_WINDOW_MS
                }
                DirectExtrasPolicy.attemptDue(
                    directEnabled = settings.state.value.encryption.directExtras,
                    peerCapable = true,
                    state = peer.state,
                    lastAttemptAtMs = peer.lastFailureAtMs,
                    nowMs = now,
                    lastAttemptStartedAtMs = peer.lastAttemptStartedAtMs,
                    unstableStreak = peer.unstableStreak,
                ) && DirectExtrasPolicy.globalAutomaticAttemptDue(
                    automaticAttemptStartsMs,
                    now,
                )
            }
        }
        if (!due) {
            // No attempt was made, so no failure pill is
            // owed for this suppression — unless an
            // attempt is already connecting, whose arm
            // this suppression must not steal.
            synchronized(lock) {
                if (peer.state !=
                    DirectExtrasPolicy.ConnectionState.CONNECTING
                ) {
                    peer.failureNoticeArm = null
                }
            }
            // Advanced log, throttled to one entry per
            // minute per decision so route-triggered
            // suppressions cannot flood it. Names the
            // backoff decision (cooldown vs unstable
            // backoff vs global budget vs manual floor)
            // with streak and retry timing in the summary.
            val backoffKey = when {
                manual -> "manual-floor-or-busy"
                peer.state ==
                    DirectExtrasPolicy.ConnectionState.FAILED ->
                    "failure-cooldown"
                else -> "unstable-backoff-or-global-budget"
            }
            val logBackoff = synchronized(lock) {
                val nowMs = System.currentTimeMillis()
                if (peer.lastBackoffLogKey == backoffKey &&
                    nowMs - peer.lastBackoffLogAtMs < 60_000L
                ) {
                    false
                } else {
                    peer.lastBackoffLogKey = backoffKey
                    peer.lastBackoffLogAtMs = nowMs
                    true
                }
            }
            if (logBackoff) {
                recorder.recordEvent(
                    "direct-backoff-suppressed",
                    "reason=$backoffKey" +
                        diagnosticSummary(canonical),
                )
            }
            val state = synchronized(lock) { peer.state }
            when {
                manual && state == DirectExtrasPolicy.ConnectionState.CONNECTED ->
                    noteEvent(canonical, "Manual direct retry skipped: already connected")
                manual && state == DirectExtrasPolicy.ConnectionState.CONNECTING ->
                    noteEvent(canonical, "Manual direct retry skipped: already connecting")
                !manual && state == DirectExtrasPolicy.ConnectionState.FAILED ->
                    noteEvent(
                        canonical,
                        "Direct retry waiting for the failure cooldown",
                        error = true,
                    )
                !manual && state ==
                    DirectExtrasPolicy.ConnectionState.DISCONNECTED ->
                    noteEvent(
                        canonical,
                        "Direct reconnect waiting: setup SMS " +
                            "spacing/backoff after short-lived drops",
                        error = true,
                    )
            }
            return@launch
        }
        // No-path preflight (Kristin, 2026-12-30): with
        // no internet anywhere and no local transport
        // there is no IP path to try, so the offer SMS
        // would be spent on an attempt that cannot
        // connect. Spend nothing, start no cooldown (a
        // later thread open retries the moment a path
        // exists), and leave the no-internet pill when
        // this attempt was armed. Wi-Fi/Ethernet without
        // internet is LOCAL_ONLY and still tries: host
        // candidates can reach a same-network peer.
        if (DirectFailureNoticePolicy.currentPath(context) ==
            DirectFailureNoticePolicy.NetworkPath.NO_PATH
        ) {
            val arm = synchronized(lock) {
                val armed = peer.failureNoticeArm
                peer.failureNoticeArm = null
                armed
            }
            noteEvent(
                canonical,
                "No direct attempt: no internet or local network path",
                error = true,
            )
            recorder.recordEvent(
                "direct-no-path",
                "armed=${arm != null}" + diagnosticSummary(canonical),
            )
            if (arm != null) {
                reportFailureNotice(
                    canonical,
                    arm,
                    DirectFailureNoticePolicy.NetworkPath.NO_PATH,
                )
            }
            return@launch
        }
        // Claim the start synchronously so rapid taps (or a
        // route-triggered attempt racing the tap) cannot
        // send two offers. Released when startOffer returns;
        // by then the state is CONNECTING/CONNECTED/FAILED.
        var expandedAttempt = false
        val claimed = synchronized(lock) {
            if (peer.attemptStarting) {
                false
            } else {
                peer.attemptStarting = true
                peer.lastAttemptStartedAtMs = System.currentTimeMillis()
                peer.lastExtrasSubId = subId
                if (!manual) {
                    automaticAttemptStartsMs.add(peer.lastAttemptStartedAtMs)
                }
                // Expansion is decided only after the
                // normal gates above passed (cooldown,
                // backoff, global budget, manual floor),
                // and the arm is consumed by this attempt
                // either way it ends.
                expandedAttempt = DirectExtrasPolicy.expandedRetryDue(
                    armedAtMs = peer.expandedRetryArmedAtMs,
                    lastOmittedCandidates = peer.lastSignalOmittedCandidates,
                    lastWasExpanded = peer.lastSignalExpanded,
                    manual = manual,
                    nowMs = peer.lastAttemptStartedAtMs,
                )
                if (expandedAttempt) peer.expandedRetryArmedAtMs = 0L
                peer.lastSignalOmittedCandidates = 0
                peer.lastSignalExpanded = false
                true
            }
        }
        if (!claimed) return@launch
        try {
            if (runCatching { blockedRepo.isBlocked(canonical) }.getOrDefault(true)) {
                synchronized(lock) { peer.failureNoticeArm = null }
                noteEvent(canonical, "No direct attempt: peer is blocked", error = true)
                return@launch
            }
            noteEvent(
                canonical,
                if (manual) {
                    "Starting manual direct connection retry"
                } else {
                    "Starting direct connection"
                },
            )
            startOffer(canonical, subId, expandedAttempt)
        } finally {
            synchronized(lock) { peer.attemptStarting = false }
        }
    }
}

internal suspend fun DirectExtrasManager.refreshCapability(canonical: String): Boolean {
    val capable = runCatching {
        peers.laterCapabilityFlags(canonical).webrtcExtrasCapable
    }.getOrDefault(false)
    synchronized(lock) { capableCache[canonical] = capable }
    return capable
}

internal suspend fun DirectExtrasManager.startOffer(
    canonical: String,
    subId: Int?,
    expanded: Boolean = false,
) {
    val sessionId = random.nextLong()
    val connection = createConnection(canonical) ?: run {
        markFailure(canonical, "factory unavailable")
        return
    }
    val peer = synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }.also {
            it.connection = connection
            it.sessionId = sessionId
            it.initiator = true
            it.state = DirectExtrasPolicy.ConnectionState.CONNECTING
        }
    }
    beginAttemptDiagnostics(canonical)
    publishState(canonical)
    val channel = runCatching {
        connection.createDataChannel(
            DirectExtrasManager.CHANNEL_LABEL,
            DataChannel.Init().apply {
                ordered = true
                protocol = DirectExtrasManager.CHANNEL_PROTOCOL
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
    val tunnelIp = currentTunnelIp()
    val signal = localSdp?.let {
        DirectSignalCodec.fromSdp(
            DirectSignalCodec.Kind.OFFER,
            sessionId,
            it,
            expanded = expanded,
            preferredHostAddress = tunnelIp,
        )
    }
    if (signal == null) {
        fail(canonical, "offer had no usable candidates")
        return
    }
    updateDiagnostics(canonical) {
        it.localCandidatesSent = signalCandidateSummary(signal)
        it.lastSignalOmittedCandidates = signal.omittedCandidates
        it.lastSignalExpanded = expanded
        it.tunnelCandidate = tunnelCandidateLabel(tunnelIp, signal)
    }
    if (expanded) {
        recorder.recordEvent(
            "direct-expanded-retry",
            "kind=offer candidatesSent=${signal.candidates.size}" +
                " omitted=${signal.omittedCandidates}" +
                diagnosticSummary(canonical),
        )
    }
    val payload = DirectSignalCodec.encode(signal)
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
        fail(canonical, "offer signaling send refused")
    } else {
        // The fragments dispatched, so the sent stamp is
        // honest either way — but a radio-rejection verdict
        // can land during dispatch pacing and fail the
        // attempt before this returns, and the offer-sent
        // event must not overwrite that failure in the
        // readout (Kristin screenshot, 2026-12-28: last
        // event "offer sent" over a signal-rejected error).
        updateDiagnostics(canonical) {
            it.offerSentAtMs = System.currentTimeMillis()
        }
        val stillConnecting = synchronized(lock) {
            peerStates[canonical]?.let {
                it.state == DirectExtrasPolicy.ConnectionState.CONNECTING &&
                    it.sessionId == sessionId
            } ?: false
        }
        if (stillConnecting) {
            noteEvent(canonical, "Direct offer sent by encrypted SMS")
        }
    }
}

internal fun DirectExtrasManager.armTimeout(canonical: String) {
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

/**
 * Return-to-thread check for a kept-alive but ICE-
 * interrupted connection: if ICE has not recovered
 * within the grace now the app is foreground, close it
 * clean (established drop, no cooldown) and start one
 * fresh setup attempt, bounded by the reconnect spacing
 * and the usual guards. Recovery inside the window
 * costs zero SMS.
 */
internal fun DirectExtrasManager.armRecoveryCheck(canonical: String, subId: Int?) {
    val job = appScope.launch {
        delay(DirectExtrasManager.DISCONNECT_GRACE_MS)
        val stillInterrupted = synchronized(lock) {
            peerStates[canonical]?.let {
                it.state == DirectExtrasPolicy.ConnectionState.CONNECTED &&
                    it.iceDisconnectedAtMs > 0L
            } ?: false
        }
        if (!stillInterrupted) return@launch
        closePeer(canonical, "ice disconnected and did not recover", failed = true)
        val capable = synchronized(lock) { capableCache[canonical] }
        if (capable != false) {
            maybeAttempt(canonical, subId, capable)
        }
    }
    synchronized(lock) {
        peerStates[canonical]?.let {
            it.recoveryJob?.cancel()
            it.recoveryJob = job
        }
    }
}

internal fun DirectExtrasManager.touchIdle(canonical: String) {
    val job = appScope.launch {
        delay(DirectExtrasPolicy.IDLE_TEARDOWN_MS)
        closePeer(canonical, "idle, no extras for 5 minutes")
    }
    val connected = synchronized(lock) {
        peerStates[canonical]?.let {
            it.idleJob?.cancel()
            it.idleJob = job
            it.state == DirectExtrasPolicy.ConnectionState.CONNECTED
        } ?: false
    }
    // Real activity is also the wakelock refresh: the
    // lock deadline tracks the idle deadline, so
    // screen-off inside the idle window keeps the CPU
    // (and therefore heartbeat/consent traffic) alive,
    // while heartbeat traffic itself never refreshes
    // either bound. Only a connected peer holds it.
    if (connected) directWakeLock?.onRealActivity(canonical)
}

internal fun DirectExtrasManager.fail(canonical: String, reason: String) {
    closePeer(canonical, reason, failed = true)
}

/**
 * A signaling fragment was rejected by the radio, so the
 * offer/answer can never reassemble on the peer. Resend
 * the same signal once (the rejection repeated on the
 * first fragment while the second was accepted, Kristin
 * logs 2026-12-28); a second rejection fails the attempt
 * now with the real reason instead of waiting out the
 * connect timeout. A stale verdict arriving after a
 * later attempt already connected is ignored.
 */
internal fun DirectExtrasManager.onSignalSendRejected(address: String, resultName: String) {
    val canonical = address.canonicalPhone()
    val retry = synchronized(lock) {
        val peer = peerStates[canonical] ?: return
        val due = DirectExtrasPolicy.signalRetryDue(
            state = peer.state,
            retryUsed = peer.signalRetryUsed,
            hasPayload = peer.lastSignalPayload != null,
        )
        if (!due) {
            null
        } else {
            peer.signalRetryUsed = true
            peer.lastSignalPayload to peer.lastSignalSubId
        }
    }
    if (retry == null) {
        val connecting = synchronized(lock) {
            peerStates[canonical]?.state ==
                DirectExtrasPolicy.ConnectionState.CONNECTING
        }
        if (connecting) {
            fail(canonical, "signal SMS rejected by radio ($resultName)")
        }
        return
    }
    // The rejected fragment never left the phone, so the
    // peer cannot reassemble the offer/answer. Resend the
    // same payload once after a short pause (the sibling
    // fragment is still dispatching through pacing). A
    // duplicate offer carries the same session id and is
    // ignored peer-side if the first somehow arrived.
    noteEvent(
        canonical,
        "Direct signal fragment rejected by radio ($resultName); " +
            "resending the signal once",
        error = true,
    )
    recorder.recordEvent(
        "direct-signal-retry",
        "reason=$resultName" + diagnosticSummary(canonical),
    )
    appScope.launch {
        delay(DirectExtrasPolicy.SIGNAL_RETRY_DELAY_MS)
        val stillConnecting = synchronized(lock) {
            peerStates[canonical]?.state ==
                DirectExtrasPolicy.ConnectionState.CONNECTING
        }
        if (!stillConnecting) return@launch
        val payload = retry.first ?: return@launch
        val outcome = sendManager.get().sendWebRtcSignal(
            canonical,
            payload,
            retry.second,
        )
        if (outcome !is com.relay.sms.core.result.Outcome.Success) {
            fail(canonical, "signal SMS resend refused")
        } else {
            // Stamp the resend even if a second rejection
            // verdict already failed the attempt during
            // dispatch pacing — the readout must show the
            // one resend happened — but do not overwrite
            // that failure as the last event.
            updateDiagnostics(canonical) {
                it.signalResentAtMs = System.currentTimeMillis()
            }
            val stillConnecting = synchronized(lock) {
                peerStates[canonical]?.state ==
                    DirectExtrasPolicy.ConnectionState.CONNECTING
            }
            if (stillConnecting) {
                noteEvent(canonical, "Direct signal resent by encrypted SMS")
            }
        }
    }
}

/**
 * Arms the one expanded-candidate retry after a capped
 * setup failure that omitted candidates. Established
 * drops never call this: their candidates demonstrably
 * worked. An expanded failure does not re-arm, so the
 * third fragment is spent at most once per episode
 * automatically; manual Retry may still expand.
 */
internal fun DirectExtrasManager.armExpandedRetry(canonical: String) {
    synchronized(lock) {
        val peer = peerStates[canonical] ?: return
        if (DirectExtrasPolicy.expandedRetryArms(
                omittedCandidates = peer.lastSignalOmittedCandidates,
                wasExpanded = peer.lastSignalExpanded,
                setupFailed = true,
            )
        ) {
            peer.expandedRetryArmedAtMs = System.currentTimeMillis()
        }
    }
}

internal fun DirectExtrasManager.markFailure(canonical: String, reason: String) {
    armExpandedRetry(canonical)
    synchronized(lock) {
        peerStates.getOrPut(canonical) { DirectExtrasManager.PeerState() }.also {
            it.state = DirectExtrasPolicy.ConnectionState.FAILED
            it.lastFailureAtMs = System.currentTimeMillis()
            // A local factory failure is neither "no
            // internet" nor "they may be offline": no
            // pill, and the arm must not linger.
            it.failureNoticeArm = null
        }
    }
    publishState(canonical)
    noteEvent(canonical, "Direct connection failed: $reason", error = true)
    recorder.recordEvent(
        "direct-failed",
        "reason=$reason" + diagnosticSummary(canonical),
    )
}

internal fun DirectExtrasManager.closeAll(reason: String) {
    val addresses = synchronized(lock) { peerStates.keys.toList() }
    addresses.forEach { closePeer(it, reason) }
}

internal fun DirectExtrasManager.closePeer(canonical: String, reason: String, failed: Boolean = false) {
    var establishedDrop = false
    val closing = synchronized(lock) {
        val peer = peerStates[canonical] ?: return
        val channel = peer.channel
        val connection = peer.connection
        val connectedAt = peer.connectedAtMs
        // A drop after the channel opened is a clean
        // disconnect, not a setup failure: no cooldown,
        // so returning to the thread reconnects on its
        // own instead of needing manual Retry.
        val isFailure = DirectExtrasPolicy.teardownIsFailure(
            state = peer.state,
            connectedAtMs = connectedAt,
            failed = failed,
        )
        establishedDrop = failed && !isFailure
        if (connectedAt > 0L) {
            val lifetimeMs = System.currentTimeMillis() - connectedAt
            peer.lastConnectionLifetimeMs = lifetimeMs
            // Short-lived established drops lengthen the
            // automatic reconnect backoff; a stable
            // lifetime (including a clean idle teardown)
            // resets it. Pre-connect failures keep the
            // 30-minute cooldown and do not count here.
            peer.unstableStreak = DirectExtrasPolicy.nextUnstableStreak(
                streak = peer.unstableStreak,
                established = true,
                lifetimeMs = lifetimeMs,
            )
        }
        peer.channel = null
        peer.connection = null
        peer.connectedAtMs = 0L
        peer.timeoutJob?.cancel()
        peer.idleJob?.cancel()
        peer.recoveryJob?.cancel()
        peer.keepaliveJob?.cancel()
        peer.keepaliveJob = null
        peer.iceDisconnectedAtMs = 0L
        peer.state = if (isFailure) {
            peer.lastFailureAtMs = System.currentTimeMillis()
            DirectExtrasPolicy.ConnectionState.FAILED
        } else {
            if (establishedDrop) peer.lastFailureAtMs = 0L
            DirectExtrasPolicy.ConnectionState.DISCONNECTED
        }
        Triple(channel, connection, connectedAt)
    }
    // Connection over for any reason (idle, drop,
    // disabled, failure): this peer no longer holds
    // the screen-off wakelock.
    directWakeLock?.onPeerClosed(canonical)
    // Last connected peer gone: the warm-connection
    // foreground service and its notification go too.
    val anyConnected = synchronized(lock) {
        peerStates.values.any {
            it.state == DirectExtrasPolicy.ConnectionState.CONNECTED
        }
    }
    if (!anyConnected) DirectConnectionService.stop(context)
    if (closing.third > 0L) {
        smsCounter?.recordDirectConnectedDuration(
            System.currentTimeMillis() - closing.third,
        )
    }
    if (failed && !establishedDrop) armExpandedRetry(canonical)
    // A bounded attempt armed by a thread open, manual
    // Retry, or media send failed to establish: one
    // deduped in-thread pill of the matching kind. An
    // established drop never pills — the connection DID
    // establish — a clean close never pills, and a
    // suppressed attempt cleared the arm in
    // maybeAttempt. The kind reads the path at failure
    // time: a network lost mid-attempt is honestly
    // "no internet", anything else is "may be offline".
    val noticeArm = synchronized(lock) {
        val peer = peerStates[canonical]
        val armed = peer?.failureNoticeArm
        peer?.failureNoticeArm = null
        if (failed && !establishedDrop) armed else null
    }
    if (noticeArm != null) {
        reportFailureNotice(
            canonical,
            noticeArm,
            DirectFailureNoticePolicy.currentPath(context),
        )
    }
    // A dead channel keeps no partial media reassembly.
    runCatching { mediaReceiver?.get()?.onChannelClosed(canonical) }
    runCatching { closing.first?.close() }
    runCatching { closing.first?.dispose() }
    runCatching { closing.second?.close() }
    runCatching { closing.second?.dispose() }
    publishState(canonical)
    noteEvent(
        canonical,
        when {
            establishedDrop ->
                "Direct connection dropped: $reason " +
                    "(was connected " +
                    "${(System.currentTimeMillis() - closing.third) / 1000L}s; " +
                    "automatic reconnect is spacing/backoff bounded)"
            failed -> "Direct connection failed: $reason"
            else -> "Direct connection closed: $reason"
        },
        error = failed && !establishedDrop,
    )
    recorder.recordEvent(
        if (failed && !establishedDrop) "direct-failed" else "direct-closed",
        "reason=$reason" + diagnosticSummary(canonical),
    )
}

/**
 * Reports one armed direct failure: a THREAD arm
 * records its pill now; a MEDIA arm parks its kind
 * until the media gate's MMS fallback decision is
 * real, so the pill never claims media went by MMS
 * when the send failed instead (see
 * [recordPendingMediaFailureNotice]).
 */
internal fun DirectExtrasManager.reportFailureNotice(
    canonical: String,
    arm: DirectFailureNoticePolicy.Arm,
    path: DirectFailureNoticePolicy.NetworkPath,
) {
    val kind = DirectFailureNoticePolicy.kindFor(arm, path)
    when (arm) {
        DirectFailureNoticePolicy.Arm.MEDIA -> synchronized(lock) {
            peerStates.getOrPut(canonical) {
                DirectExtrasManager.PeerState()
            }.pendingMediaNoticeKind = kind
        }
        DirectFailureNoticePolicy.Arm.THREAD -> appScope.launch {
            runCatching {
                mediaNoticeRecorder?.get()?.recordFailure(canonical, kind)
            }
        }
    }
}

/**
 * Records the parked media-failure pill, if any, once
 * the caller has decided the media is going by MMS.
 * Consumes the parked kind either way; a media send
 * that failed outright never calls this, so no pill
 * claims an MMS that did not happen.
 */
internal suspend fun DirectExtrasManager.recordPendingMediaFailureNotice(
    address: String,
) {
    val canonical = address.canonicalPhone()
    if (canonical.isEmpty()) return
    val kind = synchronized(lock) {
        val peer = peerStates[canonical]
        val parked = peer?.pendingMediaNoticeKind
        peer?.pendingMediaNoticeKind = null
        parked
    } ?: return
    runCatching {
        mediaNoticeRecorder?.get()?.recordFailure(canonical, kind)
    }
}
