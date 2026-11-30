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
 * Round 68 — read receipts (Relay-to-Relay, data SMS): the
 * send side. One 14-byte packet ([ReadReceiptPacket.encode])
 * as a data SMS on the handshake port, via the same sender the
 * probes use — invisible, never stored, no new permission.
 * The send is synchronous and returns the radio's verdict,
 * like a probe send: the caller (the thread ViewModel) owns
 * the gating (its own toggle, 1:1, live E2E session) and the
 * dedup (one receipt per "read up to" watermark), and decides
 * when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): a read receipt is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet — a receipt frame to a non-Relay
 * phone would be silently dropped by its OS, but there is no
 * reason to spend the segment finding that out. The toggle
 * gates the send in the caller, next to the session check.
 */
@Singleton
class ReadReceiptSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
) {
    /**
     * Sends one read receipt to [address] — "everything dated
     * at or before [readUpToMs] has been read" — from the
     * subscription [subId] (`null` = the system default).
     * Returns `true` when the radio accepted the send.
     */
    fun sendReadReceipt(address: String, subId: Int?, readUpToMs: Long): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = ReadReceiptPacket.encode(readUpToMs),
            kind = DataSmsKind.READ_RECEIPT,
        )
}
