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

    fun route(
        directEnabled: Boolean,
        smsFallbackEnabled: Boolean,
        connected: Boolean,
        peerCapable: Boolean,
    ): Route = when {
        directEnabled && connected -> Route.DIRECT
        // An old peer cannot receive direct signaling, and a
        // user who turned direct off has not opted into the
        // new paused-fallback behavior for that peer. Keep
        // today's SMS extras in both cases; the force toggle
        // governs capable peers when direct merely failed or
        // has not connected yet.
        !directEnabled || !peerCapable -> Route.SMS_FALLBACK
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
     * Glare rule when both phones offer at once: the smaller
     * unsigned session id wins and its owner stays initiator;
     * the other abandons its offer and answers. Equal ids are
     * a replay of the same offer, never a second session.
     */
    fun localOfferWins(localSessionId: Long, remoteSessionId: Long): Boolean =
        java.lang.Long.compareUnsigned(localSessionId, remoteSessionId) < 0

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
