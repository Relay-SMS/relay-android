/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 67 — last active / presence (Relay-to-Relay, data SMS):
 * the send side. One 7-byte packet ([PresencePacket.encode]) as
 * a data SMS on the handshake port, via the same sender the
 * probes use — invisible, never stored, no new permission. The
 * send is synchronous and returns the radio's verdict, like a
 * probe send: the caller (the thread ViewModel) owns the
 * throttling ([PresencePolicy]) and decides when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): presence is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet — a presence frame to a non-Relay phone
 * would be silently dropped by its OS, but there is no reason
 * to spend the segment finding that out. The toggle gates the
 * send in the caller, next to the session check.
 *
 * Round 72 — groups: [sendGroupPresence] sends the group frame
 * ([GroupPresencePacket], 23 bytes — the group id plus the
 * state byte) to every member of the group, so the receivers
 * know WHICH group and WHO is viewing (the sender is the
 * data-SMS origin address). Same gate as 1:1, on the group
 * being encrypted ([GroupEncryptionState.Encrypted]) — the
 * caller checks. The group id needs the full member list
 * (thread + ourselves), which is a suspend lookup
 * ([E2eGroupSessionManager.resolveMemberList]), so the group
 * send is suspend while the 1:1 send stays synchronous. One
 * data SMS per member per event — a VIEWING plus its 20 s
 * heartbeats in a group of N costs at most 3 × (N − 1) segments
 * a minute (same budget shape as group typing, per member).
 */
@Singleton
class PresenceSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    // Carrier blocking (2026-12-11): no presence heartbeat into
    // a carrier block — a VIEWING every 20 s is exactly the
    // automatic traffic that deepens it. Nullable with a null
    // default so hand-constructed tests keep compiling; Hilt
    // provides the real store.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
) {
    /**
     * Clock seam for the coalescing gate's tests. A var, not a
     * constructor parameter: Hilt cannot bind `() -> Long`
     * (CI MissingBinding, 2026-12-12).
     */
    internal var nowMs: () -> Long = System::currentTimeMillis

    // VIEWING coalescing (2026-12-12): last accepted VIEWING per
    // canonical peer. Thread open/close flapping across screens
    // (each with its own ViewModel) previously emitted a VIEWING
    // per flap; the peer already holds the signal inside
    // [PresencePolicy.VIEWING_COALESCE_MS], so a repeat is
    // dropped here, at the one sender every path shares. A STOP
    // clears the entry, so leaving and genuinely returning
    // re-sends at once. Heartbeats (20 s+) inside a live episode
    // are also coalesced at 45 s — the receiver's active window
    // is 45 s, so the signal never lapses, and the ping rate to
    // an unresponsive peer halves before the policy backoff
    // slows it further.
    private val lastViewingAtMs = mutableMapOf<String, Long>()

    /** True when this VIEWING is a coalesced duplicate (and records a fresh one). */
    private fun coalesceViewing(address: String): Boolean {
        val canonical = address.canonicalPhone()
        val now = nowMs()
        return synchronized(lastViewingAtMs) {
            val last = lastViewingAtMs[canonical]
            if (last != null && now - last < PresencePolicy.VIEWING_COALESCE_MS) {
                true
            } else {
                lastViewingAtMs[canonical] = now
                false
            }
        }
    }

    /** A STOP ends the episode: the next VIEWING is never coalesced. */
    private fun clearViewing(address: String) {
        synchronized(lastViewingAtMs) {
            lastViewingAtMs.remove(address.canonicalPhone())
        }
    }

    /**
     * Sends one presence packet to [address] (VIEWING when
     * [viewing] is true, STOP when false), from the subscription
     * [subId] (`null` = the system default). Returns `true` when
     * the radio accepted the send.
     */
    fun sendPresence(address: String, subId: Int?, viewing: Boolean): Boolean {
        if (carrierBlockStore?.isAutomaticBlocked() == true) return false
        if (viewing && coalesceViewing(address)) return true
        if (!viewing) clearViewing(address)
        return dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = PresencePacket.encode(viewing),
            kind = DataSmsKind.PRESENCE,
        )
    }

    /**
     * Round 72 — sends one group presence packet to every
     * member of the group ([memberAddresses] = the thread's
     * addresses, the other members — never ourselves). The
     * group id is derived from the full member list, so this
     * suspends on the session manager's lookup. Returns `true`
     * when at least one member's send was accepted; `false`
     * when the member list (and so the group id) could not be
     * resolved, or every send failed. Best-effort per member:
     * one member's failure never blocks the rest. The mirror
     * of [TypingIndicatorSender.sendGroupTyping].
     */
    suspend fun sendGroupPresence(
        memberAddresses: List<String>,
        subId: Int?,
        viewing: Boolean,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val packet = runCatching {
            GroupPresencePacket.encode(E2eGroupWireFormat.deriveGroupIdHex(full), viewing)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            if (sendGroupData(address, subId, packet, viewing)) anySent = true
        }
        return anySent
    }

    /** One group presence data SMS on the handshake port; `true` when accepted. */
    private fun sendGroupData(
        address: String,
        subId: Int?,
        data: ByteArray,
        viewing: Boolean,
    ): Boolean {
        if (carrierBlockStore?.isAutomaticBlocked() == true) return false
        if (viewing && coalesceViewing(address)) return true
        if (!viewing) clearViewing(address)
        return dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.PRESENCE,
        )
    }
}
