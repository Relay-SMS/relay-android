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
 */
@Singleton
class PresenceSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
) {
    /**
     * Sends one presence packet to [address] (VIEWING when
     * [viewing] is true, STOP when false), from the subscription
     * [subId] (`null` = the system default). Returns `true` when
     * the radio accepted the send.
     */
    fun sendPresence(address: String, subId: Int?, viewing: Boolean): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = PresencePacket.encode(viewing),
            kind = DataSmsKind.PRESENCE,
        )
}
