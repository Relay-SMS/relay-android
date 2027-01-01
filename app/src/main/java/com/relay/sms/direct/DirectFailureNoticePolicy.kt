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
import com.relay.sms.data.local.db.entity.E2eNoticeKind

/**
 * Which direct-failure pill a bounded attempt leaves in
 * the 1:1 thread (Kristin, 2026-12-30): two distinct
 * notices, short because Relay has several connection
 * types and the pill must not blur them.
 *
 * 1. This phone has no usable path at all, so direct
 *    literally cannot be tried: "No internet
 *    connection, so Relay direct can't connect. Texts
 *    still send as encrypted SMS."
 * 2. An attempt actually ran and the peer never
 *    answered (phone off, no internet on their side,
 *    or ICE could not find a path): "Couldn't
 *    establish a direct connection — they may be
 *    offline. Texts still send as encrypted SMS, or
 *    tap Retry in Details."
 *
 * A media send that fell back gets the media variant of
 * the same reason, naming the MMS fallback, recorded
 * only once the fallback decision is real — never
 * claiming media went by MMS when it failed instead.
 *
 * The honest-detection rule: Wi-Fi or Ethernet without
 * internet is NOT "can't connect" — host candidates
 * can still reach a peer on the same local network
 * with no internet at all, so that attempt runs and
 * its failure is the peer-offline pill. Only when no
 * network offers internet AND no local transport
 * exists is there genuinely no path to try. Internet
 * capability without validation (captive portal,
 * validation still lagging) also still tries: the
 * no-internet pill must never be a guess.
 */
object DirectFailureNoticePolicy {

    /** What armed the pill: a thread/manual attempt, or a media send. */
    enum class Arm {
        THREAD,
        MEDIA,
    }

    /** This phone's usable path for a direct attempt, right now. */
    enum class NetworkPath {
        /** Some network declares internet: try normally. */
        USABLE,

        /**
         * Wi-Fi/Ethernet present but no internet: a
         * same-network peer may still connect by host
         * candidates, so the attempt still runs.
         */
        LOCAL_ONLY,

        /**
         * No internet anywhere and no local transport:
         * there is no IP path to try, so no setup SMS
         * is spent and the no-internet pill is honest.
         */
        NO_PATH,

        /** The platform would not say: try, never claim. */
        UNKNOWN,
    }

    /** One network's transports/capabilities, platform-free for tests. */
    data class NetworkSnapshot(
        val wifi: Boolean = false,
        val cellular: Boolean = false,
        val ethernet: Boolean = false,
        val vpn: Boolean = false,
        val internet: Boolean = false,
    )

    /**
     * Classifies [networks] (every network the platform
     * reports, not just the default: a non-default
     * Wi-Fi can still carry host candidates). An empty
     * list is [NetworkPath.NO_PATH] only when the
     * platform actually answered — callers pass null
     * for "could not read" and get [NetworkPath.UNKNOWN].
     */
    fun classify(networks: List<NetworkSnapshot>?): NetworkPath {
        if (networks == null) return NetworkPath.UNKNOWN
        if (networks.any { it.internet }) return NetworkPath.USABLE
        if (networks.any { it.wifi || it.ethernet }) {
            return NetworkPath.LOCAL_ONLY
        }
        return NetworkPath.NO_PATH
    }

    /**
     * The pill kind for [arm] ending on [path]. Only
     * [NetworkPath.NO_PATH] earns the no-internet
     * wording; every attempted failure — usable,
     * local-only, or unknown — is the peer-offline
     * wording, whose "may be offline" stays honest
     * when the real cause was ICE or their network.
     */
    fun kindFor(arm: Arm, path: NetworkPath): E2eNoticeKind = when (arm) {
        Arm.THREAD -> if (path == NetworkPath.NO_PATH) {
            E2eNoticeKind.DIRECT_NO_INTERNET
        } else {
            E2eNoticeKind.DIRECT_PEER_OFFLINE
        }
        Arm.MEDIA -> if (path == NetworkPath.NO_PATH) {
            E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET
        } else {
            // The legacy kind keeps its stored name; its
            // wording is now the peer-offline media
            // variant, so old rows re-render truthfully.
            E2eNoticeKind.DIRECT_CONNECT_FAILED
        }
    }

    /**
     * How long after a connect-timeout failure a late answer
     * for that exact session still proves the peer alive
     * (Kristin log 2027-01-01: offer 12:53, answer 12:54,
     * ignored as a mismatch, retry not until 1:24). The
     * answer SMS simply outlived the 30-second connect
     * window; the peer was there all along.
     */
    const val LATE_ANSWER_REVIVE_WINDOW_MS: Long = 5L * 60L * 1000L

    /**
     * Whether a late answer may revive one fresh bounded
     * attempt: we were the initiator, the answer names the
     * exact failed session, the failure is inside
     * [LATE_ANSWER_REVIVE_WINDOW_MS], and this session has
     * not already revived once. Group state plays no part:
     * group fragments ride an already-open 1:1 channel under
     * their own op ids and never touch the session id, so a
     * group ack can never satisfy [sessionMatches] here.
     * The fresh attempt still goes through the automatic
     * gates (global hourly budget included); only the
     * failure cooldown it just disproved is cleared.
     */
    fun lateAnswerReviveDue(
        state: DirectExtrasPolicy.ConnectionState,
        initiator: Boolean,
        sessionMatches: Boolean,
        lastFailureAtMs: Long,
        alreadyRevived: Boolean,
        nowMs: Long,
    ): Boolean =
        initiator &&
            sessionMatches &&
            !alreadyRevived &&
            state == DirectExtrasPolicy.ConnectionState.FAILED &&
            lastFailureAtMs > 0L &&
            nowMs - lastFailureAtMs <= LATE_ANSWER_REVIVE_WINDOW_MS

    /**
     * Whether [kind] may be recorded for this peer:
     * encrypted 1:1 only, and the peer must have
     * declared the capability the attempt was for —
     * direct extras for a thread/manual pill, direct
     * media for a media pill. An older build failing
     * an extras attempt is not a media failure, and a
     * plain/group/blocked thread never reaches here
     * (the arm sites gate those before arming).
     */
    fun mayRecord(
        kind: E2eNoticeKind,
        peerEncrypted: Boolean,
        webrtcExtrasCapable: Boolean,
        directMediaCapable: Boolean,
    ): Boolean {
        if (!peerEncrypted) return false
        return when (kind) {
            E2eNoticeKind.DIRECT_NO_INTERNET,
            E2eNoticeKind.DIRECT_PEER_OFFLINE,
            -> webrtcExtrasCapable
            E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET,
            E2eNoticeKind.DIRECT_CONNECT_FAILED,
            -> directMediaCapable
            else -> false
        }
    }

    /** Every direct-failure kind, for the store's dedupe family. */
    val failureKinds: Set<E2eNoticeKind> = setOf(
        E2eNoticeKind.DIRECT_NO_INTERNET,
        E2eNoticeKind.DIRECT_PEER_OFFLINE,
        E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET,
        E2eNoticeKind.DIRECT_CONNECT_FAILED,
    )

    /**
     * Reads this phone's current [NetworkPath] from
     * ConnectivityManager. ACCESS_NETWORK_STATE is
     * already declared; a missing manager or a
     * permission quirk degrades to
     * [NetworkPath.UNKNOWN] (try, never claim), never
     * a crash.
     */
    fun currentPath(context: Context): NetworkPath = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return NetworkPath.UNKNOWN
        val snapshots = manager.allNetworks.mapNotNull { network ->
            manager.getNetworkCapabilities(network)?.let { capabilities ->
                NetworkSnapshot(
                    wifi = capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI,
                    ),
                    cellular = capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR,
                    ),
                    ethernet = capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_ETHERNET,
                    ),
                    vpn = capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN,
                    ),
                    internet = capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    ),
                )
            }
        }
        classify(snapshots)
    }.getOrDefault(NetworkPath.UNKNOWN)
}
