/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.system.carrier.CarrierBlockStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 62 — typing indicators (Relay-to-Relay, data SMS): the
 * send side. One 7-byte packet ([E2eHandshake.encodeTyping]) as
 * a data SMS on the handshake port, via the same sender the
 * probes use — invisible, never stored, no new permission. The
 * send is synchronous and returns the radio's verdict, like a
 * probe send: the caller (the thread ViewModel) owns the
 * throttling ([TypingIndicatorPolicy]) and decides when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): typing is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet — a typing frame to a non-Relay phone
 * would be silently dropped by its OS, but there is no reason
 * to spend the segment finding that out. The toggle gates the
 * send in the caller, next to the session check.
 *
 * Round 65 — groups: [sendGroupTyping] sends the group frame
 * ([E2eHandshake.encodeGroupTyping], 23 bytes — the group id
 * plus the state byte) to every member of the group, so the
 * receivers know WHICH group and WHO is typing (the sender is
 * the data-SMS origin address). Same gate as 1:1, on the group
 * being encrypted ([GroupEncryptionState.Encrypted]) — the
 * caller checks. The group id needs the full member list
 * (thread + ourselves), which is a suspend lookup
 * ([E2eGroupSessionManager.resolveMemberList]), so the group
 * send is suspend while the 1:1 send stays synchronous. One
 * data SMS per member per event — a 30-second typing burst in
 * a group of N costs at most 7 × (N − 1) segments (1 start +
 * 5 heartbeats + 1 stop, same budget as 1:1, per member).
 */
@Singleton
class TypingIndicatorSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    // Carrier blocking (2026-12-11): no automatic signal into
    // a carrier block. Nullable with a null default so
    // hand-constructed tests keep compiling; Hilt provides
    // the real store.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Direct extras (WebRTC 1:1): typing prefers the data
    // channel and pauses instead of SMS when the peer is
    // direct-capable, direct is down, and SMS fallback extras
    // are off. Lazy + nullable for hand-constructed tests.
    private val directExtras:
    dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
) {
    /** Explicit Carrier-safe-off override for signals only. */
    fun allowSignalsAfterExplicitOverride() {
        carrierBlockStore?.allowSignalsAfterExplicitOverride()
    }

    /**
     * Sends one typing packet to [address] (START when [typing]
     * is true, STOP when false), from the subscription [subId]
     * (`null` = the system default). Returns `true` when the
     * radio accepted the send.
     */
    fun sendTyping(address: String, subId: Int?, typing: Boolean): Boolean =
        sendData(address, subId, E2eHandshake.encodeTyping(typing))

    /**
     * Round 65 — sends one group typing packet to every member
     * of the group ([memberAddresses] = the thread's addresses,
     * the other members — never ourselves). The group id is
     * derived from the full member list, so this suspends on
     * the session manager's lookup. Returns `true` when at
     * least one member's send was accepted; `false` when the
     * member list (and so the group id) could not be resolved,
     * or every send failed. Best-effort per member: one
     * member's failure never blocks the rest.
     */
    suspend fun sendGroupTyping(
        memberAddresses: List<String>,
        subId: Int?,
        typing: Boolean,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val packet = runCatching {
            E2eHandshake.encodeGroupTyping(E2eGroupWireFormat.deriveGroupIdHex(full), typing)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            if (sendData(address, subId, packet)) anySent = true
        }
        return anySent
    }

    /** One data SMS on the handshake port; `true` when accepted. */
    private fun sendData(address: String, subId: Int?, data: ByteArray): Boolean {
        // 1:1 typing only (group typing packet type differs):
        // direct/paused never touches the carrier, so neither
        // the carrier-block gate nor SMS coalescing applies.
        if (com.relay.sms.direct.DirectExtrasPolicy.isDirectPacket(data)) {
            when (directExtras?.get()?.route(address, data, subId ?: -1)) {
                com.relay.sms.direct.DirectExtrasPolicy.Route.DIRECT,
                com.relay.sms.direct.DirectExtrasPolicy.Route.PAUSED,
                -> return true
                else -> Unit
            }
        }
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        // Coalescing (2026-12-11): replaceable signals
        // inside a 1 s window collapse to the first —
        // the next state change/heartbeat re-sends, and
        // the receiver expires stale state anyway.
        if (!CarrierBlockStore.tryAcquireSignal(address, "typing", 1_000L)) {
            return false
        }
        val sent = dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.TYPING,
        )
        if (sent &&
            com.relay.sms.direct.DirectExtrasPolicy.isDirectPacket(data)
        ) {
            directExtras?.get()?.noteFallbackSent(address)
        }
        return sent
    }
}
