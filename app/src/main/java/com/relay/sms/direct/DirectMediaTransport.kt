/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.core.ext.canonicalPhone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.DataChannel
import java.io.File

/**
 * Sending half of direct media, as extensions on
 * [DirectExtrasManager] so the manager file itself does
 * not grow (it carries a Detekt LargeClass baseline): the
 * bounded connection attempt a media send may start, the
 * BEGIN/DATA/ack exchange with `bufferedAmount`
 * backpressure, and the inbound media packet dispatch.
 *
 * One op is one MMS unit (a whole media message or one HD
 * chunk); the final ack is therefore the per-chunk ack.
 * Every failure here is a plain `false`/enum the caller
 * turns into exactly one MMS fallback — this layer never
 * dispatches anything itself.
 */

/** How a direct media op ended, before the MMS decision. */
internal enum class DirectMediaSendResult {
    /** Final ack (or BEGIN already-have): peer stored it. */
    DELIVERED,

    /** Refused, dropped, or un-acked: caller falls back to MMS once. */
    FALLBACK,

    /** User cancelled mid-op: caller dispatches nothing. */
    CANCELLED,
}

/**
 * Inbound BEGIN/DATA/ACK/CANCEL dispatch from the channel
 * observer. Acks complete the sender's pending deferred;
 * the rest goes to the receiver, whose replies ride the
 * same channel.
 */
@Suppress("ReturnCount")
internal fun DirectExtrasManager.onMediaPacket(canonical: String, bytes: ByteArray) {
    val ack = DirectMediaCodec.decodeAck(bytes)
    if (ack != null) {
        synchronized(lock) { pendingMediaAcks[ack.opId] }?.complete(ack)
        return
    }
    val receiver = mediaReceiver?.get() ?: return
    val reply: (ByteArray) -> Unit = { packet ->
        val channel = synchronized(lock) { peerStates[canonical]?.channel }
        if (channel != null && sendOnChannel(channel, packet)) {
            stampOutboundPacket(canonical)
        }
    }
    when (bytes[5]) {
        DirectMediaCodec.TYPE_BEGIN -> {
            val begin = DirectMediaCodec.decodeBegin(bytes) ?: return
            appScope.launch {
                runCatching { receiver.onBegin(canonical, begin, reply) }
                    .onFailure {
                        recorder.record("direct-media-begin", it)
                    }
            }
        }
        DirectMediaCodec.TYPE_DATA -> {
            val data = DirectMediaCodec.decodeData(bytes) ?: return
            appScope.launch {
                runCatching { receiver.onData(canonical, data, reply) }
                    .onFailure {
                        recorder.record("direct-media-data", it)
                    }
            }
        }
        DirectMediaCodec.TYPE_CANCEL -> {
            val opId = DirectMediaCodec.decodeCancel(bytes) ?: return
            receiver.onCancel(canonical, opId)
        }
        else -> Unit
    }
}

/**
 * Ensures a channel for a media send: warm returns at
 * once; disconnected starts ONE attempt inside the
 * existing budget (cooldown/backoff/global cap still
 * apply — a suppressed attempt returns false promptly
 * rather than holding the media) and waits bounded for
 * the outcome; connecting (a thread-open attempt already
 * in flight) waits for that attempt. [isCancelled] is
 * polled so a user cancel during the wait stops the send
 * with no MMS fallback. The failure pill is armed here
 * and recorded by the close path only when an attempt
 * actually ran and failed to establish.
 *
 * Returns true only with an open, non-interrupted channel.
 */
@Suppress("ReturnCount")
internal suspend fun DirectExtrasManager.ensureConnectedForMedia(
    address: String,
    subId: Int?,
    isCancelled: suspend () -> Boolean,
): DirectMediaSendResult {
    val canonical = address.canonicalPhone()
    if (canonical.isEmpty()) return DirectMediaSendResult.FALLBACK
    if (isConnected(canonical)) return DirectMediaSendResult.DELIVERED
    val state = synchronized(lock) { peerStates[canonical]?.state }
    when (state) {
        DirectExtrasPolicy.ConnectionState.CONNECTED ->
            return DirectMediaSendResult.FALLBACK
        // Waiting on a thread-open attempt: upgrade its
        // arm so a failure leaves the media variant,
        // not the texts-only pill.
        DirectExtrasPolicy.ConnectionState.CONNECTING ->
            synchronized(lock) {
                peerStates.getOrPut(canonical) {
                    DirectExtrasManager.PeerState()
                }.failureNoticeArm =
                    DirectFailureNoticePolicy.Arm.MEDIA
            }
        else -> {
            synchronized(lock) {
                peerStates.getOrPut(canonical) {
                    DirectExtrasManager.PeerState()
                }.failureNoticeArm =
                    DirectFailureNoticePolicy.Arm.MEDIA
            }
            val capable = synchronized(lock) { capableCache[canonical] }
            maybeAttempt(canonical, subId, capable)
        }
    }
    val startedAtMs = System.currentTimeMillis()
    val deadline = startedAtMs + DirectMediaPolicy.CONNECT_WAIT_MS
    while (System.currentTimeMillis() < deadline) {
        if (isCancelled()) {
            // Cancelled media dispatches nothing: no pill
            // may claim an MMS fallback that never ran.
            synchronized(lock) {
                peerStates[canonical]?.failureNoticeArm = null
                peerStates[canonical]?.pendingMediaNoticeKind = null
            }
            return DirectMediaSendResult.CANCELLED
        }
        if (isConnected(canonical)) return DirectMediaSendResult.DELIVERED
        val (now, lastFailureAtMs) = synchronized(lock) {
            val peer = peerStates[canonical]
            peer?.state to (peer?.lastFailureAtMs ?: 0L)
        }
        val elapsed = System.currentTimeMillis() - startedAtMs
        // Inside the failure cooldown no attempt can start:
        // fall back at once, chunk after chunk, instead of
        // re-waiting the claim grace every time.
        val inCooldown = now ==
            DirectExtrasPolicy.ConnectionState.FAILED &&
            lastFailureAtMs in 1 until startedAtMs &&
            System.currentTimeMillis() - lastFailureAtMs <
            DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS
        if (inCooldown) {
            synchronized(lock) {
                peerStates[canonical]?.failureNoticeArm = null
                peerStates[canonical]?.pendingMediaNoticeKind = null
            }
            return DirectMediaSendResult.FALLBACK
        }
        // Failed, or back to disconnected with no attempt in
        // flight (suppressed by backoff/global budget): fall
        // back instead of waiting out the deadline. The
        // grace covers maybeAttempt's async claim, so an
        // attempt that is merely starting is not misread.
        val attemptOver = now ==
            DirectExtrasPolicy.ConnectionState.FAILED ||
            now == DirectExtrasPolicy.ConnectionState.DISCONNECTED
        if (elapsed > DirectMediaTransport.ATTEMPT_CLAIM_GRACE_MS && attemptOver) {
            return DirectMediaSendResult.FALLBACK
        }
        delay(DirectMediaTransport.CONNECT_POLL_MS)
    }
    return DirectMediaSendResult.FALLBACK
}

/**
 * Streams one media op over the open channel: BEGIN, its
 * verdict, DATA with backpressure, final ack. The caller
 * has already ensured the connection; any refusal, drop,
 * or timeout is [DirectMediaSendResult.FALLBACK] (one MMS),
 * a user cancel is [DirectMediaSendResult.CANCELLED] (no
 * MMS, and a CANCEL packet so the peer drops the partial).
 */
@Suppress("ReturnCount", "LongParameterList")
internal suspend fun DirectExtrasManager.sendMediaDirect(
    address: String,
    parts: List<DirectMediaCodec.Part>,
    partFiles: List<File>,
    sentAtMs: Long,
    isCancelled: suspend () -> Boolean,
): DirectMediaSendResult {
    val canonical = address.canonicalPhone()
    val channel = synchronized(lock) {
        val peer = peerStates[canonical] ?: return DirectMediaSendResult.FALLBACK
        if (peer.state != DirectExtrasPolicy.ConnectionState.CONNECTED ||
            peer.iceDisconnectedAtMs > 0L
        ) {
            return DirectMediaSendResult.FALLBACK
        }
        peer.channel
    } ?: return DirectMediaSendResult.FALLBACK

    val opId = random.nextLong()
    val begin = runCatching {
        DirectMediaCodec.encodeBegin(
            DirectMediaCodec.Begin(opId, sentAtMs, parts),
        )
    }.getOrNull() ?: return DirectMediaSendResult.FALLBACK

    val beginAck = CompletableDeferred<DirectMediaCodec.Ack>()
    synchronized(lock) { pendingMediaAcks[opId] = beginAck }
    try {
        if (!sendOnChannel(channel, begin)) {
            return DirectMediaSendResult.FALLBACK
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val verdict = awaitAck(
            beginAck,
            DirectMediaPolicy.BEGIN_ACK_TIMEOUT_MS,
            isCancelled,
        ) ?: return cancelOrFallback(channel, opId, isCancelled)
        when (verdict.status) {
            DirectMediaCodec.AckStatus.ALREADY_HAVE -> {
                noteEvent(canonical, "Media already stored by peer; no MMS")
                return DirectMediaSendResult.DELIVERED
            }
            DirectMediaCodec.AckStatus.REFUSED ->
                return DirectMediaSendResult.FALLBACK
            DirectMediaCodec.AckStatus.OK -> Unit
        }
        val finalAck = CompletableDeferred<DirectMediaCodec.Ack>()
        synchronized(lock) { pendingMediaAcks[opId] = finalAck }
        val streamed = streamParts(
            canonical,
            channel,
            opId,
            partFiles,
            isCancelled,
        )
        if (streamed != DirectMediaSendResult.DELIVERED) {
            if (streamed == DirectMediaSendResult.CANCELLED) {
                sendOnChannel(channel, DirectMediaCodec.encodeCancel(opId))
            }
            return streamed
        }
        val ack = awaitAck(
            finalAck,
            DirectMediaPolicy.FINAL_ACK_TIMEOUT_MS,
            isCancelled,
        ) ?: return cancelOrFallback(channel, opId, isCancelled)
        return if (ack.status == DirectMediaCodec.AckStatus.OK) {
            noteEvent(canonical, "Media carried directly, peer acked")
            DirectMediaSendResult.DELIVERED
        } else {
            DirectMediaSendResult.FALLBACK
        }
    } finally {
        synchronized(lock) { pendingMediaAcks.remove(opId) }
    }
}

/** DATA packets for every part, paced by bufferedAmount. */
@Suppress("ReturnCount", "LongParameterList")
private suspend fun DirectExtrasManager.streamParts(
    canonical: String,
    channel: DataChannel,
    opId: Long,
    partFiles: List<File>,
    isCancelled: suspend () -> Boolean,
): DirectMediaSendResult {
    val deadline = System.currentTimeMillis() +
        DirectMediaPolicy.STREAM_DEADLINE_MS
    for ((partIndex, file) in partFiles.withIndex()) {
        val bytes = runCatching { file.readBytes() }.getOrNull()
            ?: return DirectMediaSendResult.FALLBACK
        var offset = 0
        while (offset < bytes.size) {
            if (isCancelled()) return DirectMediaSendResult.CANCELLED
            if (System.currentTimeMillis() > deadline) {
                return DirectMediaSendResult.FALLBACK
            }
            if (!awaitBufferDrain(channel, deadline, isCancelled)) {
                return if (isCancelled()) {
                    DirectMediaSendResult.CANCELLED
                } else {
                    DirectMediaSendResult.FALLBACK
                }
            }
            val end = minOf(
                offset + DirectMediaCodec.DATA_CHUNK_BYTES,
                bytes.size,
            )
            val packet = DirectMediaCodec.encodeData(
                opId,
                partIndex,
                offset,
                bytes.copyOfRange(offset, end),
            )
            if (!sendOnChannel(channel, packet)) {
                return DirectMediaSendResult.FALLBACK
            }
            offset = end
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
    }
    return DirectMediaSendResult.DELIVERED
}

/**
 * Backpressure: hold DATA while libwebrtc's send buffer is
 * at/above the high-water mark, so a slow peer cannot make
 * the whole part queue in memory. False on deadline, a
 * closed channel, or cancel.
 */
private suspend fun awaitBufferDrain(
    channel: DataChannel,
    deadlineMs: Long,
    isCancelled: suspend () -> Boolean,
): Boolean {
    while (true) {
        val buffered = runCatching { channel.bufferedAmount() }
            .getOrDefault(Long.MAX_VALUE)
        if (buffered < DirectMediaPolicy.BUFFERED_HIGH_WATER_BYTES) {
            return channel.state() == DataChannel.State.OPEN
        }
        if (System.currentTimeMillis() > deadlineMs || isCancelled()) {
            return false
        }
        delay(DirectMediaPolicy.BUFFERED_POLL_MS)
    }
}

/**
 * Waits one ack, polling the cancel check so a user cancel
 * does not wait out the full ack timeout. Null on timeout
 * or cancel; the caller distinguishes via [isCancelled].
 */
private suspend fun awaitAck(
    ack: CompletableDeferred<DirectMediaCodec.Ack>,
    timeoutMs: Long,
    isCancelled: suspend () -> Boolean,
): DirectMediaCodec.Ack? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0L) return null
        val slice = minOf(remaining, DirectMediaTransport.ACK_POLL_MS)
        val result = withTimeoutOrNull(slice) { ack.await() }
        if (result != null) return result
        if (isCancelled()) return null
    }
}

private suspend fun DirectExtrasManager.cancelOrFallback(
    channel: DataChannel,
    opId: Long,
    isCancelled: suspend () -> Boolean,
): DirectMediaSendResult =
    if (isCancelled()) {
        sendOnChannel(channel, DirectMediaCodec.encodeCancel(opId))
        DirectMediaSendResult.CANCELLED
    } else {
        DirectMediaSendResult.FALLBACK
    }

/** Poll cadences for the media connect/ack waits. */
internal object DirectMediaTransport {
    const val CONNECT_POLL_MS: Long = 100L
    const val ACK_POLL_MS: Long = 100L

    /** Grace for maybeAttempt's async claim before "suppressed" reads. */
    const val ATTEMPT_CLAIM_GRACE_MS: Long = 750L
}
