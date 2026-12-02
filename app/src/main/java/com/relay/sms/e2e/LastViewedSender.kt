/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 73 — last active / presence (Relay-to-Relay, data SMS):
 * the send side of the boot-ping fix. One last-viewed packet
 * ([LastViewedPacket.encode], 15 bytes) as a data SMS on the
 * handshake port, via the same sender the probes use —
 * invisible, never stored, no new permission. The send is
 * synchronous and returns the radio's verdict, like a presence
 * send: the caller ([BootStatusResponder]) owns the gating
 * and decides when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): last-viewed is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet. The toggle gates the send in the
 * caller, next to the session check — the frame IS presence
 * information, so it follows the presence toggle.
 *
 * Round 73 — groups: [sendGroupLastViewed] sends the group
 * frame ([GroupLastViewedPacket], 31 bytes — the group id plus
 * the timestamp) to every member of the group, so the receivers
 * know WHICH group and WHO last viewed it (the sender is the
 * data-SMS origin address). Unlike [PresenceSender
 * .sendGroupPresence], the group id is handed in, not derived
 * here — the responder already resolved it from the boot
 * request — so the group send stays synchronous. One data SMS
 * per member per boot answer: a boot answer in a group of N
 * costs at most N − 1 segments, once per boot, not per
 * heartbeat.
 */
@Singleton
class LastViewedSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
) {
    /**
     * Sends one last-viewed packet to [address], carrying the
     * time this phone last viewed the 1:1 thread with them
     * ([viewedAtMs], epoch millis), from the subscription
     * [subId] (`null` = the system default). Returns `true`
     * when the radio accepted the send.
     */
    fun sendLastViewed(address: String, subId: Int?, viewedAtMs: Long): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = LastViewedPacket.encode(viewedAtMs),
            kind = DataSmsKind.LAST_VIEWED,
        )

    /**
     * Round 73 — sends one group last-viewed packet to every
     * member of the group ([memberAddresses] = the thread's
     * addresses, the other members — never ourselves),
     * carrying the time this phone last viewed that group
     * thread ([viewedAtMs], epoch millis) under [groupIdHex].
     * Returns `true` when at least one member's send was
     * accepted; `false` when every send failed. Best-effort
     * per member: one member's failure never blocks the rest.
     */
    fun sendGroupLastViewed(
        memberAddresses: List<String>,
        subId: Int?,
        groupIdHex: String,
        viewedAtMs: Long,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val packet = runCatching {
            GroupLastViewedPacket.encode(groupIdHex, viewedAtMs)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            if (sendGroupData(address, subId, packet)) anySent = true
        }
        return anySent
    }

    /** One group last-viewed data SMS on the handshake port; `true` when accepted. */
    private fun sendGroupData(address: String, subId: Int?, data: ByteArray): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.LAST_VIEWED,
        )
}
