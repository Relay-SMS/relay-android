/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

/**
 * Pure due/repeat rules for the direct presence
 * heartbeat and keepalive ping (Kristin, 2026-12-29).
 * Cadence constants live in [DirectExtrasPolicy] with
 * the other direct timing bounds.
 */
object DirectHeartbeatPolicy {

    /**
     * Whether a presence heartbeat is due: viewing, and
     * the last heartbeat (or the connect stamp, before
     * the first) is at least [DirectExtrasPolicy.PRESENCE_HEARTBEAT_MS] old.
     * Real outbound traffic does not defer it — the point
     * is the presence state refresh as much as the path
     * traffic — but the cadence bound means at most one
     * tiny packet per interval per connected peer.
     */
    fun presenceHeartbeatDue(
        nowMs: Long,
        viewing: Boolean,
        lastHeartbeatSentAtMs: Long,
    ): Boolean =
        viewing &&
            lastHeartbeatSentAtMs > 0L &&
            nowMs - lastHeartbeatSentAtMs >= DirectExtrasPolicy.PRESENCE_HEARTBEAT_MS

    /**
     * Whether a keepalive ping is due on the outbound
     * side: no real outbound packet and no ping for a
     * quiet window. This is the both-directions guard
     * for the one-sided case — peer viewing and
     * heartbeating presence to us while we are away:
     * inbound is never quiet, so an inbound-only rule
     * would never send anything back, and the path
     * would carry traffic one way only.
     */
    fun keepalivePingDue(
        nowMs: Long,
        lastOutboundAtMs: Long,
        lastPingSentAtMs: Long,
    ): Boolean =
        lastOutboundAtMs > 0L &&
            nowMs - maxOf(lastOutboundAtMs, lastPingSentAtMs) >=
            DirectExtrasPolicy.KEEPALIVE_QUIET_MS

    /**
     * Whether an inbound presence packet is a heartbeat
     * repeat of the previous one (identical bytes). A
     * repeat proves the path is alive and refreshes the
     * peer's presence expiry, but it must NOT reset the
     * idle teardown: two phones left open in a thread
     * would otherwise heartbeat each other forever and
     * the five-minute idle bound would never fire
     * (Kristin, 2026-12-30). Real activity — entering
     * the thread, typing, texts, a presence state
     * change — resets idle; a silent stare tears the
     * connection down cleanly after the idle window,
     * and re-entering inside the window reuses it with
     * no setup SMS.
     */
    fun isPresenceHeartbeatRepeat(
        previous: ByteArray?,
        current: ByteArray,
    ): Boolean =
        previous != null &&
            current.size >= 6 &&
            current[5] == 0x06.toByte() &&
            previous.contentEquals(current)
}
