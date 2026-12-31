/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.PresencePacket
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Presence heartbeat + keepalive loop for one connected
 * peer (Kristin, 2026-12-29). Her log showed established
 * host-to-host connections over Wi-Fi + VPN going
 * ICE-disconnected ~20-27s after connect on a ~26s cycle,
 * recovering briefly each time, until ICE failed.
 *
 * While this phone is viewing the thread, the latest
 * viewing presence packet re-sends over the open channel
 * every [DirectExtrasPolicy.PRESENCE_HEARTBEAT_MS]: no
 * SMS spend (the channel is already open, and the
 * heartbeat stops with it instead of falling back), the
 * traffic may keep the path — sleeping radio, VPN/NAT
 * UDP mapping — alive, and "Active now" stays honest
 * past the receiver's 10-minute expiry. SMS presence
 * stays no-heartbeat exactly as before.
 *
 * When we are not viewing (away, presence toggle off, or
 * no presence packet cached yet), a tiny ping covers the
 * path instead, due on outbound quiet so traffic flows
 * both directions even when only the peer is viewing and
 * heartbeating to us; the peer's pong answers it. The
 * loop keeps running while ICE is interrupted: outbound
 * traffic is exactly what reopens a slept radio or an
 * expired mapping, so a heartbeat/ping during the
 * interruption can be the recovery.
 *
 * Idle/battery bound: heartbeat traffic never resets
 * the idle teardown, sent or received. The connection
 * still dies five minutes after the last real activity
 * (entering the thread, typing, texts, a presence state
 * change), even if both phones sit open in the thread
 * heartbeating — otherwise two idle phones would keep
 * each other awake indefinitely. Re-entering the thread
 * inside the window touches idle and reuses the
 * connection with no setup SMS; after teardown, return
 * reconnects through the normal bounded attempt path.
 * Worst case while viewing: one tiny packet per 10s
 * per connected peer, plus the peer's, for at most the
 * idle window after real activity.
 * A frozen peer process cannot pong or heartbeat; the
 * counters in the advanced log separate that case from
 * a path that dies despite traffic flowing.
 */
internal fun DirectExtrasManager.armKeepalive(canonical: String) {
    val job = appScope.launch {
        while (true) {
            delay(DirectExtrasPolicy.KEEPALIVE_CHECK_MS)
            // Expiry sweep for the screen-off wakelock:
            // heartbeat traffic must never extend it, and
            // a missed close must not hold it past its
            // deadline while this loop still runs.
            directWakeLock?.sweep()
            val now = System.currentTimeMillis()
            val appSettings = settings.state.value
            val presenceAllowed =
                appSettings.encryption.directExtras &&
                    appSettings.encryption.presenceIndicators &&
                    appSettings.mode != DeviceMode.CLIENT
            val packet = synchronized(lock) {
                val peer = peerStates[canonical] ?: return@launch
                if (peer.state !=
                    DirectExtrasPolicy.ConnectionState.CONNECTED
                ) {
                    return@launch
                }
                val presence = peer.latestPresence
                val viewing = presenceAllowed &&
                    presence != null &&
                    PresencePacket.decode(presence) == true
                when {
                    DirectHeartbeatPolicy.presenceHeartbeatDue(
                        now,
                        viewing,
                        maxOf(
                            peer.lastPresenceHeartbeatAtMs,
                            peer.connectedAtMs,
                        ),
                    ) -> {
                        peer.lastPresenceHeartbeatAtMs = now
                        peer.presenceHeartbeatsSent++
                        peer.channel to presence!!.copyOf()
                    }
                    !viewing && DirectHeartbeatPolicy.keepalivePingDue(
                        now,
                        maxOf(
                            peer.lastOutboundPacketAtMs,
                            peer.connectedAtMs,
                        ),
                        peer.lastPingSentAtMs,
                    ) -> {
                        peer.lastPingSentAtMs = now
                        peer.pingsSent++
                        peer.channel to
                            DirectKeepaliveCodec.encodePing(
                                ++peer.keepaliveSeq,
                            )
                    }
                    else -> null
                }
            }
            val channel = packet?.first
            if (packet != null && channel != null) {
                // Deliberately no idle touch: heartbeat
                // traffic must not extend the connection
                // past the five-minute idle teardown.
                sendOnChannel(channel, packet.second)
            }
        }
    }
    synchronized(lock) {
        peerStates[canonical]?.let {
            it.keepaliveJob?.cancel()
            it.keepaliveJob = job
        }
    }
}
