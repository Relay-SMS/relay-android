/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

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

internal fun DirectExtrasManager.observer(canonical: String): PeerConnection.Observer =
    object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            when (state) {
                PeerConnection.IceConnectionState.FAILED ->
                    fail(canonical, "ice failed")
                PeerConnection.IceConnectionState.DISCONNECTED ->
                    appScope.launch {
                        delay(DirectExtrasManager.DISCONNECT_GRACE_MS)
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

internal fun DirectExtrasManager.observeChannel(canonical: String, channel: DataChannel) {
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
        val retryAfter = if (
            state == DirectExtrasPolicy.ConnectionState.FAILED &&
            peer != null && peer.lastFailureAtMs > 0L
        ) {
            peer.lastFailureAtMs + DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS
        } else {
            0L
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
        )
    }
    statesState.update { it + (canonical to snapshot.first) }
    diagnosticsState.update { it + (canonical to snapshot.second) }
}
