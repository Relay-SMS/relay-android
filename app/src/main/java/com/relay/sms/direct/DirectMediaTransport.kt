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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Receiver packet order: the channel is ordered, but each
 * packet launches on a multi-thread scope — without this
 * mutex DATA frames could be processed out of order and
 * the receiver's strict-offset check would drop the op
 * (whole-file streaming makes that near-certain).
 */
private val mediaPacketMutex = Mutex()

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
    // Transfer cancel needs no receiver: we are the sender.
    if (bytes.size > 5 && bytes[5] == DirectMediaCodec.TYPE_CANCEL) {
        val transferId = DirectMediaCodec.decodeTransferCancel(bytes)
        if (transferId != null) {
            synchronized(lock) {
                if (peerCancelledTransfers.size >= 64) {
                    peerCancelledTransfers.clear()
                }
                peerCancelledTransfers += transferId
            }
            // A chunked transfer (group media is chunked MMS
            // to every member; direct streaming is 1:1 only)
            // has no media gate polling the set above — its
            // dispatch loop stops only on the cancel
            // tombstone. Route the cancel through the same
            // validated stop as the SMS chunk-cancel, or a
            // receiver with an open channel cancels here, the
            // SMS cancel is skipped as redundant, and the
            // sender keeps dispatching every remaining chunk
            // (Kristin, 2027-01-01 group video: every
            // receiver cancelled, sender never stopped).
            chunkResender?.let { resender ->
                appScope.launch {
                    runCatching {
                        resender.get().onDirectTransferCancel(
                            canonical,
                            transferId,
                        )
                    }.onFailure {
                        recorder.record("direct-chunk-cancel", it)
                    }
                }
            }
            noteEvent(canonical, "Peer cancelled media transfer directly")
            return
        }
    }
    val receiver = mediaReceiver?.get() ?: return
    val reply: (ByteArray) -> Unit = { packet ->
        val channel = synchronized(lock) { peerStates[canonical]?.channel }
        if (channel != null && sendOnChannel(channel, packet)) {
            stampOutboundPacket(canonical)
        }
    }
    fun dispatch(tag: String, block: suspend () -> Unit) {
        appScope.launch {
            runCatching { mediaPacketMutex.withLock { block() } }
                .onFailure { recorder.record(tag, it) }
        }
    }
    when (bytes[5]) {
        DirectMediaCodec.TYPE_BEGIN -> {
            if (DirectMediaCodec.isStreamPacket(bytes)) {
                val begin = DirectMediaCodec.decodeBeginV2(bytes) ?: return
                dispatch("direct-media-stream-begin") {
                    receiver.onBeginV2(canonical, begin, reply)
                }
            } else {
                val begin = DirectMediaCodec.decodeBegin(bytes) ?: return
                dispatch("direct-media-begin") {
                    receiver.onBegin(canonical, begin, reply)
                }
            }
        }
        DirectMediaCodec.TYPE_DATA -> {
            if (DirectMediaCodec.isStreamPacket(bytes)) {
                val data = DirectMediaCodec.decodeDataV2(bytes) ?: return
                dispatch("direct-media-stream-data") {
                    receiver.onDataV2(canonical, data, reply)
                }
            } else {
                val data = DirectMediaCodec.decodeData(bytes) ?: return
                dispatch("direct-media-data") {
                    receiver.onData(canonical, data, reply)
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

/** Whole-file stream outcome plus how far it got (retry rule). */
internal data class DirectMediaStreamOutcome(
    val result: DirectMediaSendResult,
    /** Fraction of bytes that left the channel buffer, 0..1. */
    val progressFraction: Double,
)

/**
 * Whole-file streaming send (Kristin, 2026-12-31): BEGIN
 * v2, its verdict, DATA v2 frames with 2 MiB/512 KiB
 * hysteresis backpressure, final ack after the receiver's
 * one durable insert. Smooth progress is bytes queued
 * minus the channel's bufferedAmount. Cancel either side
 * sends/observes the transfer cancel and dispatches no
 * MMS; any other failure reports its progress fraction so
 * the caller can apply the >50% one-retry rule before
 * chunked-MMS restart. One timing log line per op, no
 * content or identifiers.
 */
@Suppress("ReturnCount", "LongParameterList")
internal suspend fun DirectExtrasManager.sendMediaStreamDirect(
    address: String,
    transferId: String,
    partName: String,
    ciphertextFile: File,
    sha256: ByteArray,
    keyPayload: ByteArray,
    sentAtMs: Long,
    isCancelled: suspend () -> Boolean,
    onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
): DirectMediaStreamOutcome {
    val totalBytes = ciphertextFile.length()
    fun outcome(
        result: DirectMediaSendResult,
        sentBytes: Long,
    ) = DirectMediaStreamOutcome(
        result,
        if (totalBytes > 0L) {
            (sentBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0)
        } else {
            0.0
        },
    )
    val canonical = address.canonicalPhone()
    val channel = synchronized(lock) {
        val peer = peerStates[canonical]
            ?: return outcome(DirectMediaSendResult.FALLBACK, 0L)
        if (peer.state != DirectExtrasPolicy.ConnectionState.CONNECTED ||
            peer.iceDisconnectedAtMs > 0L
        ) {
            return outcome(DirectMediaSendResult.FALLBACK, 0L)
        }
        peer.channel
    } ?: return outcome(DirectMediaSendResult.FALLBACK, 0L)

    val opId = random.nextLong()
    val begin = runCatching {
        DirectMediaCodec.encodeBeginV2(
            DirectMediaCodec.BeginV2(
                opId = opId,
                transferId = transferId,
                sentAtMs = sentAtMs,
                partName = partName,
                totalBytes = totalBytes.toInt(),
                sha256 = sha256,
                keyPayload = keyPayload,
            ),
        )
    }.getOrNull() ?: return outcome(DirectMediaSendResult.FALLBACK, 0L)

    val startedAtMs = System.currentTimeMillis()
    var beginAckMs = -1L
    var streamMs = -1L
    var queuedBytes = 0L
    fun sentBytes(): Long {
        val buffered = runCatching { channel.bufferedAmount() }
            .getOrDefault(0L)
        return (queuedBytes - buffered).coerceIn(0L, totalBytes)
    }
    fun logTiming(result: DirectMediaSendResult) {
        noteEvent(
            canonical,
            "direct-media-stream bytes=$totalBytes " +
                "beginAckMs=$beginAckMs streamMs=$streamMs " +
                "totalMs=${System.currentTimeMillis() - startedAtMs} " +
                "result=$result",
        )
    }

    val beginAck = CompletableDeferred<DirectMediaCodec.Ack>()
    synchronized(lock) { pendingMediaAcks[opId] = beginAck }
    try {
        if (!sendOnChannel(channel, begin)) {
            logTiming(DirectMediaSendResult.FALLBACK)
            return outcome(DirectMediaSendResult.FALLBACK, 0L)
        }
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val verdict = awaitAck(
            beginAck,
            DirectMediaPolicy.BEGIN_ACK_TIMEOUT_MS,
            isCancelled,
        )
        beginAckMs = System.currentTimeMillis() - startedAtMs
        if (verdict == null) {
            val result = if (isCancelled()) {
                sendOnChannel(
                    channel,
                    DirectMediaCodec.encodeCancel(
                        opId,
                        DirectMediaCodec.VERSION_V2,
                    ),
                )
                DirectMediaSendResult.CANCELLED
            } else {
                DirectMediaSendResult.FALLBACK
            }
            logTiming(result)
            return outcome(result, sentBytes())
        }
        when (verdict.status) {
            DirectMediaCodec.AckStatus.ALREADY_HAVE -> {
                noteEvent(canonical, "Media already stored by peer; no MMS")
                logTiming(DirectMediaSendResult.DELIVERED)
                return outcome(DirectMediaSendResult.DELIVERED, totalBytes)
            }
            DirectMediaCodec.AckStatus.REFUSED -> {
                logTiming(DirectMediaSendResult.FALLBACK)
                return outcome(DirectMediaSendResult.FALLBACK, 0L)
            }
            DirectMediaCodec.AckStatus.OK -> Unit
        }
        val finalAck = CompletableDeferred<DirectMediaCodec.Ack>()
        synchronized(lock) { pendingMediaAcks[opId] = finalAck }
        val streamStartedAtMs = System.currentTimeMillis()
        val deadline = streamStartedAtMs +
            DirectMediaPolicy.streamDeadlineMs(totalBytes)
        val streamed = streamWholeFile(
            channel = channel,
            opId = opId,
            file = ciphertextFile,
            deadlineMs = deadline,
            isCancelled = isCancelled,
            onQueued = { queued ->
                queuedBytes = queued
                onProgress(sentBytes(), totalBytes)
            },
        )
        streamMs = System.currentTimeMillis() - streamStartedAtMs
        if (streamed != DirectMediaSendResult.DELIVERED) {
            if (streamed == DirectMediaSendResult.CANCELLED) {
                sendOnChannel(
                    channel,
                    DirectMediaCodec.encodeCancel(
                        opId,
                        DirectMediaCodec.VERSION_V2,
                    ),
                )
            }
            logTiming(streamed)
            return outcome(streamed, sentBytes())
        }
        onProgress(totalBytes, totalBytes)
        stampOutboundPacket(canonical)
        touchIdle(canonical)
        val ack = awaitAck(
            finalAck,
            DirectMediaPolicy.FINAL_ACK_TIMEOUT_MS,
            isCancelled,
        )
        val result = when {
            ack?.status == DirectMediaCodec.AckStatus.OK ->
                DirectMediaSendResult.DELIVERED
            ack == null && isCancelled() -> {
                sendOnChannel(
                    channel,
                    DirectMediaCodec.encodeCancel(
                        opId,
                        DirectMediaCodec.VERSION_V2,
                    ),
                )
                DirectMediaSendResult.CANCELLED
            }
            else -> DirectMediaSendResult.FALLBACK
        }
        if (result == DirectMediaSendResult.DELIVERED) {
            noteEvent(canonical, "Media streamed directly, peer acked")
        }
        logTiming(result)
        // A lost final ack still streamed 100%: the >50%
        // retry's BEGIN dedupes the insert receiver-side.
        return outcome(
            result,
            if (result == DirectMediaSendResult.FALLBACK) {
                totalBytes
            } else {
                sentBytes()
            },
        )
    } finally {
        synchronized(lock) { pendingMediaAcks.remove(opId) }
    }
}

/** DATA v2 frames from disk, hysteresis-paced. */
@Suppress("ReturnCount")
private suspend fun DirectExtrasManager.streamWholeFile(
    channel: DataChannel,
    opId: Long,
    file: File,
    deadlineMs: Long,
    isCancelled: suspend () -> Boolean,
    onQueued: (Long) -> Unit,
): DirectMediaSendResult {
    val input = runCatching { file.inputStream().buffered() }.getOrNull()
        ?: return DirectMediaSendResult.FALLBACK
    input.use { stream ->
        val buffer = ByteArray(DirectMediaCodec.DATA_V2_CHUNK_BYTES)
        var offset = 0
        var read = runCatching { stream.read(buffer) }.getOrDefault(-1)
        while (read >= 0) {
            if (isCancelled()) return DirectMediaSendResult.CANCELLED
            if (System.currentTimeMillis() > deadlineMs) {
                return DirectMediaSendResult.FALLBACK
            }
            if (read > 0) {
                if (!awaitStreamBufferDrain(channel, deadlineMs, isCancelled)) {
                    return if (isCancelled()) {
                        DirectMediaSendResult.CANCELLED
                    } else {
                        DirectMediaSendResult.FALLBACK
                    }
                }
                val packet = DirectMediaCodec.encodeDataV2(
                    opId,
                    offset,
                    buffer.copyOf(read),
                )
                if (!sendOnChannel(channel, packet)) {
                    return DirectMediaSendResult.FALLBACK
                }
                offset += read
                onQueued(offset.toLong())
            }
            read = runCatching { stream.read(buffer) }.getOrDefault(-1)
        }
    }
    return DirectMediaSendResult.DELIVERED
}

/**
 * Streaming backpressure with hysteresis: once the buffer
 * reaches the high-water mark, wait until it drains to
 * the low-water mark before feeding more.
 */
private suspend fun awaitStreamBufferDrain(
    channel: DataChannel,
    deadlineMs: Long,
    isCancelled: suspend () -> Boolean,
): Boolean {
    var buffered = runCatching { channel.bufferedAmount() }
        .getOrDefault(Long.MAX_VALUE)
    if (buffered < DirectMediaPolicy.STREAM_BUFFERED_HIGH_WATER_BYTES) {
        return channel.state() == DataChannel.State.OPEN
    }
    while (buffered > DirectMediaPolicy.STREAM_BUFFERED_LOW_WATER_BYTES) {
        if (System.currentTimeMillis() > deadlineMs || isCancelled()) {
            return false
        }
        if (channel.state() != DataChannel.State.OPEN) return false
        delay(DirectMediaPolicy.BUFFERED_POLL_MS)
        buffered = runCatching { channel.bufferedAmount() }
            .getOrDefault(Long.MAX_VALUE)
    }
    return channel.state() == DataChannel.State.OPEN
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

/**
 * Kristin 2026-12-31 — receiver hit cancel on an incoming
 * transfer while direct is established: tell the sender on
 * the channel itself (zero SMS; the old path always spent
 * a chunk-cancel SMS and the sender kept sending until it
 * landed). Drops our in-flight partial for the peer too
 * (media ops serialize per peer, so at most one is live).
 * False when no channel is established — the caller keeps
 * the SMS chunk-cancel for that case.
 */
@Suppress("ReturnCount")
internal fun DirectExtrasManager.sendDirectTransferCancel(
    address: String,
    transferId: String,
): Boolean {
    val canonical = address.canonicalPhone()
    if (canonical.isEmpty() || !isConnected(canonical)) return false
    val channel = synchronized(lock) { peerStates[canonical]?.channel }
        ?: return false
    val packet = runCatching {
        DirectMediaCodec.encodeTransferCancel(transferId)
    }.getOrNull() ?: return false
    if (!sendOnChannel(channel, packet)) return false
    stampOutboundPacket(canonical)
    mediaReceiver?.get()?.onChannelClosed(canonical)
    noteEvent(canonical, "Cancelled incoming media transfer directly")
    return true
}

/** True when the peer cancelled [transferId] over direct. */
internal fun DirectExtrasManager.isPeerTransferCancelled(
    transferId: String,
): Boolean = synchronized(lock) {
    transferId.lowercase() in peerCancelledTransfers
}

/** Poll cadences for the media connect/ack waits. */
internal object DirectMediaTransport {
    const val CONNECT_POLL_MS: Long = 100L
    const val ACK_POLL_MS: Long = 100L

    /** Grace for maybeAttempt's async claim before "suppressed" reads. */
    const val ATTEMPT_CLAIM_GRACE_MS: Long = 750L
}
