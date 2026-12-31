/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

/**
 * Pure timing / eligibility / notice rules for direct media
 * (Kristin, 2026-12-30), kept apart from the transport so
 * they unit-test without WebRTC.
 *
 * The connection discipline is the existing one: a media
 * send may START a connection (the ~2 setup SMS are worth
 * it against an MMS + key SMS), but only inside
 * [DirectExtrasPolicy]'s attempt budget — failure cooldown,
 * unstable-drop backoff and the global hourly cap all still
 * apply, and a suppressed attempt falls back to MMS
 * immediately instead of holding the media hostage. A warm
 * channel is always usable, including in carrier-safe mode
 * (it spends no SMS); starting one never happens in
 * carrier-safe mode, a carrier-block cooldown, client mode,
 * or to a blocked peer.
 */
object DirectMediaPolicy {

    /**
     * How long a media send waits for a connecting channel
     * (its own attempt or a thread-open attempt already in
     * flight) before falling back to MMS. The connect
     * timeout is 30s; the slack covers offer/answer SMS
     * pacing ahead of it.
     */
    const val CONNECT_WAIT_MS: Long = 40_000L

    /** BEGIN ack wait: the receiver verdict is one round trip. */
    const val BEGIN_ACK_TIMEOUT_MS: Long = 5_000L

    /**
     * Final ack wait after the last DATA packet: the
     * receiver inserts durably (files + Room + provider row)
     * before acking, so this is generous against a slow
     * disk — a needless timeout spends the MMS the direct
     * send just saved (the part-name dedupe makes the late
     * MMS harmless either way).
     */
    const val FINAL_ACK_TIMEOUT_MS: Long = 20_000L

    /**
     * Whole DATA-stream deadline for one op. 256 KiB over a
     * healthy channel is well under a second; a stream still
     * crawling at this bound is a dying path and the MMS
     * fallback serves the user better.
     */
    const val STREAM_DEADLINE_MS: Long = 60_000L

    /**
     * Backpressure: pause DATA sends while the channel's
     * bufferedAmount is at or above this, so a slow peer
     * cannot make libwebrtc queue the whole part in memory.
     */
    const val BUFFERED_HIGH_WATER_BYTES: Long = 256L * 1024L

    /** Backpressure poll cadence while above the high-water mark. */
    const val BUFFERED_POLL_MS: Long = 10L

    /**
     * Whole-file streaming backpressure (Kristin,
     * 2026-12-31): queue up to 2 MiB in the channel, resume
     * feeding once it drains to 512 KiB — at a 150 ms RTT
     * the window alone allows ~13 MB/s, so the link, not
     * the window, is the bound.
     */
    const val STREAM_BUFFERED_HIGH_WATER_BYTES: Long = 2L * 1024L * 1024L
    const val STREAM_BUFFERED_LOW_WATER_BYTES: Long = 512L * 1024L

    /**
     * Size-aware whole-file stream deadline: a fixed grace
     * plus a minimum sustained rate, capped — a dying path
     * falls back in bounded time instead of crawling, and a
     * healthy 12 MB stream is nowhere near it.
     */
    fun streamDeadlineMs(totalBytes: Long): Long {
        val rateMs = totalBytes * 1000L / STREAM_MIN_RATE_BYTES_PER_SEC
        return (STREAM_DEADLINE_BASE_MS + rateMs)
            .coerceAtMost(STREAM_DEADLINE_CAP_MS)
    }

    private const val STREAM_DEADLINE_BASE_MS: Long = 30_000L
    private const val STREAM_DEADLINE_CAP_MS: Long = 5L * 60L * 1000L
    private const val STREAM_MIN_RATE_BYTES_PER_SEC: Long = 100_000L

    /**
     * Direct dies mid-stream: one whole-file direct retry
     * when more than half the bytes had left the channel
     * (the retry's BEGIN dedupes a lost-final-ack insert);
     * below half, chunked MMS restart is cheaper than
     * re-streaming into a path that just died.
     */
    fun shouldRetryStream(progressFraction: Double, alreadyRetried: Boolean): Boolean =
        !alreadyRetried && progressFraction > 0.5

    /** Partial reassemblies kept per peer; more BEGINs refuse. */
    const val MAX_PARTIALS_PER_PEER: Int = 2

    /** A partial reassembly with no DATA for this long is dropped. */
    const val PARTIAL_EXPIRY_MS: Long = 2L * 60L * 1000L

    /**
     * One "couldn't establish direct connection" notice per
     * conversation per this window: a failed attempt is
     * worth one pill, not one per chunk of an HD transfer
     * or per thread re-open inside the failure cooldown.
     */
    const val NOTICE_DEDUPE_MS: Long = 6L * 60L * 60L * 1000L

    /**
     * Whether a media send may defer its key SMS and attempt
     * direct at all. [connected] is a warm open channel;
     * [mayStartConnection] folds carrier-safe mode and the
     * carrier-block cooldown (starting spends setup SMS).
     */
    @Suppress("LongParameterList")
    fun eligible(
        directEnabled: Boolean,
        clientMode: Boolean,
        peerBlocked: Boolean,
        peerDirectMediaCapable: Boolean,
        connected: Boolean,
        mayStartConnection: Boolean,
    ): Boolean =
        directEnabled && !clientMode && !peerBlocked &&
            peerDirectMediaCapable && (connected || mayStartConnection)

    /** Whether a failure notice is due given the last one's date. */
    fun noticeDue(lastNoticeAtMs: Long, nowMs: Long): Boolean =
        lastNoticeAtMs <= 0L || nowMs - lastNoticeAtMs >= NOTICE_DEDUPE_MS
}
