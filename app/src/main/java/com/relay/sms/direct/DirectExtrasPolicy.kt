/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

/**
 * Pure routing and attempt-budget rules for direct (WebRTC)
 * 1:1 extras. Presence, typing, and read state prefer the
 * direct channel; when it is not connected they travel by SMS
 * only when the user explicitly force-enabled SMS fallback
 * extras. Otherwise they pause instead of silently spending
 * carrier texts. Messages and media are never routed here.
 *
 * Groups are deliberately outside this slice: group extras
 * keep today's SMS behavior until a mesh design is measured.
 * A group mesh needs one peer connection per member pair and
 * no tunnel/SFU for text extras, but every pair still has its
 * own NAT success/failure and setup cost.
 */
object DirectExtrasPolicy {

    /** Minimum spacing between direct setup attempts to one peer. */
    const val ATTEMPT_COOLDOWN_MS: Long = 30L * 60L * 1000L

    /** How long a warm connection may idle before teardown. */
    const val IDLE_TEARDOWN_MS: Long = 5L * 60L * 1000L

    /** Setup must connect inside this window or fall back. */
    const val CONNECT_TIMEOUT_MS: Long = 30_000L

    /** ICE gathering cap before the compact offer/answer is sent. */
    const val GATHER_TIMEOUT_MS: Long = 4_000L

    /** Pause before the one signal resend after a radio rejection. */
    const val SIGNAL_RETRY_DELAY_MS: Long = 3_000L

    enum class Route {
        DIRECT,
        SMS_FALLBACK,
        PAUSED,
    }

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        FAILED,
    }

    /**
     * Peer capability is tri-state upstream: `null` means the peer's
     * declared capability has not been loaded yet (the first
     * extras packet after a process start, before the
     * persisted peer flags reach the in-memory cache).
     * Unknown must never read as "old peer": with direct on
     * and SMS fallback off, an unknown peer pauses exactly
     * like a capable one, or the first presence/typing/read
     * packet after every restart silently spends an SMS the
     * user turned off (Kristin, 2026-12-28: presence 3 with
     * fallback disabled). A proven old peer pauses too: the
     * fallback toggle says extras must not spend SMS when
     * direct is unavailable, and an old peer is exactly
     * that case (log 2026-12-28: presence SMS to a peer
     * declaring webrtc extras=false, fallback off). Only
     * direct-off keeps today's SMS extras, because then the
     * user has not opted into direct-or-pause at all.
     */
    fun route(
        directEnabled: Boolean,
        smsFallbackEnabled: Boolean,
        connected: Boolean,
    ): Route = when {
        directEnabled && connected -> Route.DIRECT
        !directEnabled -> Route.SMS_FALLBACK
        smsFallbackEnabled -> Route.SMS_FALLBACK
        else -> Route.PAUSED
    }

    fun attemptDue(
        directEnabled: Boolean,
        peerCapable: Boolean,
        state: ConnectionState,
        lastAttemptAtMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!directEnabled || !peerCapable) return false
        if (state == ConnectionState.CONNECTING || state == ConnectionState.CONNECTED) {
            return false
        }
        return lastAttemptAtMs <= 0L || nowMs - lastAttemptAtMs >= ATTEMPT_COOLDOWN_MS
    }

    /**
     * Manual Details retry (Kristin, 2026-12-28): one tap
     * bypasses only the automatic failure cooldown, so she can
     * try network combinations (both Wi-Fi, both mobile data,
     * VPN on/off) without waiting 30 minutes. It never
     * interrupts a live/connecting channel and still requires
     * direct on plus a peer that declared support; the manager
     * separately keeps client-mode, carrier-safe, and blocked
     * guards. Each tap starts at most one offer.
     */
    fun manualAttemptDue(
        directEnabled: Boolean,
        peerCapable: Boolean,
        state: ConnectionState,
    ): Boolean =
        directEnabled && peerCapable &&
            state != ConnectionState.CONNECTING &&
            state != ConnectionState.CONNECTED

    /**
     * Glare rule when both phones offer at once: the smaller
     * unsigned session id wins and its owner stays initiator;
     * the other abandons its offer and answers. Equal ids are
     * a replay of the same offer, never a second session.
     */
    fun localOfferWins(localSessionId: Long, remoteSessionId: Long): Boolean =
        java.lang.Long.compareUnsigned(localSessionId, remoteSessionId) < 0

    /**
     * One resend of the same offer/answer payload when a
     * signaling fragment is rejected by the radio while the
     * attempt is still connecting (Kristin logs 2026-12-28:
     * first fragment instantly rejected with
     * RESULT_NO_DEFAULT_SMS_APP, second fragment accepted;
     * the offer could never reassemble). Bounded to one:
     * a second rejection fails the attempt into the normal
     * cooldown, so a genuinely broken radio/default-app
     * state cannot drain SMS in a retry loop.
     */
    fun signalRetryDue(
        state: ConnectionState,
        retryUsed: Boolean,
        hasPayload: Boolean,
    ): Boolean =
        state == ConnectionState.CONNECTING && !retryUsed && hasPayload

    /**
     * Plain candidate summary for Details diagnostics:
     * counts by type and address family only, never the
     * addresses themselves, so a screenshot of the readout
     * does not hand out either phone's IP. Entries are
     * (type, isIpv6), e.g. ("srflx", false). A missing
     * srflx entry is the tell that STUN/NAT gave the phone
     * no public candidate to offer.
     */
    fun candidateSummary(entries: List<Pair<String, Boolean>>): String {
        if (entries.isEmpty()) return "None"
        val byType = entries.groupBy { it.first }
        val parts = byType.entries
            .sortedBy { it.key }
            .map { (type, group) ->
                val ipv4 = group.count { !it.second }
                val ipv6 = group.count { it.second }
                val families = listOfNotNull(
                    if (ipv4 > 0) "$ipv4 IPv4" else null,
                    if (ipv6 > 0) "$ipv6 IPv6" else null,
                ).joinToString(", ")
                "${group.size} $type ($families)"
            }
        return "${entries.size} total: ${parts.joinToString(", ")}"
    }

    /**
     * (type, isIpv6) from one ICE candidate SDP line, or
     * null when unparseable. The address itself is read
     * only to tell IPv4 from IPv6 and is never stored.
     */
    fun candidateKindFromSdp(sdp: String): Pair<String, Boolean>? {
        val parts = sdp.trim().removePrefix("a=").split(Regex("\\s+"))
        val typIndex = parts.indexOf("typ")
        if (typIndex < 0 || typIndex + 1 >= parts.size) return null
        val address = parts.getOrNull(4) ?: return null
        return parts[typIndex + 1] to address.contains(':')
    }

    /**
     * Network label for diagnostics, from transport flags:
     * "Wi-Fi", "Mobile data", "Wi-Fi + VPN", "No network".
     * Kristin tries combinations (both Wi-Fi, both mobile
     * data, VPN on/off), so the readout names the network
     * at attempt time and the network now.
     *
     * The qualifiers separate the cellular cases a bare
     * "No network" used to collapse (Kristin, 2026-12-28:
     * LTE showing, readout "No network", STUN host lookup
     * failing): a cellular network that exists but is not
     * the active/default network, one without internet
     * capability, and one whose internet Android has not
     * validated (captive portal, data off, no DNS) each
     * read differently, because only the validated case
     * can carry a direct connection. When the app itself
     * is denied network access (GrapheneOS network
     * permission) Android shows the app no networks at
     * all, which still reads "No network" — the readout
     * cannot distinguish that from data being off.
     */
    fun networkLabel(
        hasNetwork: Boolean,
        wifi: Boolean,
        cellular: Boolean,
        ethernet: Boolean,
        vpn: Boolean,
        active: Boolean = true,
        internet: Boolean = true,
        validated: Boolean = true,
    ): String {
        if (!hasNetwork) return "No network"
        val base = when {
            wifi -> "Wi-Fi"
            cellular -> "Mobile data"
            ethernet -> "Ethernet"
            else -> "Other network"
        }
        val withVpn = if (vpn) "$base + VPN" else base
        val qualifier = when {
            !active -> " (not the active network)"
            !internet -> " (no internet)"
            !validated -> " (internet not validated)"
            else -> ""
        }
        return withVpn + qualifier
    }

    /** Only the three 1:1 extras packet types may ride direct. */
    fun isDirectPacket(data: ByteArray): Boolean {
        if (data.size < 6) return false
        val magic = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
        if (!data.copyOfRange(0, 4).contentEquals(magic)) return false
        return when (data[5]) {
            // Typing, presence, read receipt. Group forms,
            // profile, boot-status, and every other handshake
            // packet stay on their existing SMS paths.
            0x04.toByte(), 0x06.toByte(), 0x07.toByte() -> true
            else -> false
        }
    }
}
