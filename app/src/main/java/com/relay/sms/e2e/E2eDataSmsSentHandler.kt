/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.app.Activity
import android.telephony.SmsManager
import com.relay.sms.direct.onSignalSendRejected
import javax.inject.Inject

/**
 * Round 43 — the sent-intent verdict for a handshake data SMS: the
 * radio's answer to a probe or bundle send, delivered to
 * [E2eDataSmsSentReceiver].
 *
 * The send path used to be fire-and-forget, so a radio that
 * accepted the `sendDataMessage` call and then silently rejected
 * the send was invisible — the probe counted as sent, the budget
 * drained, and nothing ever arrived. The verdict separates that
 * from a carrier loss downstream: a rejection here means the send
 * never left the phone; RESULT_OK means it did, and a later loss
 * is the carrier's (or the peer's receiver).
 *
 * RESULT_OK records an event (`e2e-sms-sent-ok`, kind + the
 * code name + the address) — a send the radio accepted and then
 * silently rejected is the exact gap this closes: before,
 * RESULT_OK was silent, so an accepted-then-rejected send looked
 * exactly like a peer without Relay. Any other code records
 * under the kind's failure tag (`e2e-probe-send` /
 * `e2e-bundle-send`, the same tags the synchronous send failure
 * uses) with the result-code name and the address. The address
 * rides the sent intent ([E2eSentIntentFactory] puts it there,
 * [E2eDataSmsSentReceiver] reads it back) — round 57
 * consistency: every per-sender event carries the sender's
 * address, a phone number already in the user's threads. A null
 * address (an intent built before round 57, or a missing extra)
 * records the verdict without one instead of dropping it.
 * Never a key, a payload byte, or message content.
 *
 * Channel wording: text-only kinds (media key, mutation,
 * disappearing setting, WebRTC signal) never travel on the
 * data-SMS port, so their rejection line must not claim it
 * did — Kristin's 2026-12-28 log read "data-SMS port" for a
 * WEBRTC_SIGNAL text fragment and sent diagnosis down the
 * wrong path. The port is named only for data kinds.
 *
 * A rejected WEBRTC_SIGNAL fragment means the offer/answer
 * can never reassemble on the peer, so the direct manager
 * is told immediately instead of waiting out the connect
 * timeout and reporting a misleading "connect timeout".
 *
 * Pure decision logic (the [E2eFailureRecorder] is the only
 * dependency) so it is testable on plain JVM — the receiver stays
 * thin glue. Never throws: [E2eFailureRecorder.record] cannot
 * throw, and the mapping is total.
 */
class E2eDataSmsSentHandler @Inject constructor(
    private val recorder: E2eFailureRecorder,
    private val directExtras: dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
) {

    fun handle(resultCode: Int, kind: DataSmsKind, address: String? = null) {
        if (resultCode == Activity.RESULT_OK) {
            val to = address?.let { " to $it" } ?: ""
            recorder.recordEvent(
                SENT_OK_TAG,
                "Handshake SMS sent$to (kind=${kind.name}): RESULT_OK.",
            )
            return
        }
        val name = resultName(resultCode)
        val forAddress = address?.let { " for $it" } ?: ""
        val channel = if (kind in TEXT_ONLY_KINDS) {
            "text SMS"
        } else {
            "data-SMS port=${E2eHandshake.E2E_DATA_SMS_PORT}"
        }
        recorder.record(
            kind.failureTag,
            E2eCryptoException(
                "Handshake SMS send rejected by radio$forAddress ($channel): $name",
            ),
        )
        if (kind == DataSmsKind.WEBRTC_SIGNAL && address != null) {
            runCatching {
                directExtras?.get()?.onSignalSendRejected(address, name)
            }
        }
    }

    private companion object {
        /** Error-log tag for the radio's RESULT_OK verdict. */
        const val SENT_OK_TAG = "e2e-sms-sent-ok"

        /** Kinds dispatched as regular text SMS only. */
        val TEXT_ONLY_KINDS = setOf(
            DataSmsKind.MEDIA_KEY,
            DataSmsKind.GROUP_MEDIA_KEY,
            DataSmsKind.MESSAGE_MUTATION,
            DataSmsKind.DISAPPEARING_SETTING,
            DataSmsKind.WEBRTC_SIGNAL,
        )
    }

    // Literal codes, not SmsManager constants: most of these
    // constants were added in API 30+ and the values are the
    // wire contract with the radio either way. Naming them
    // matters — RESULT_UNKNOWN(32) in Kristin's log was
    // RESULT_NO_DEFAULT_SMS_APP, which points at the default
    // SMS app role, not at WebRTC or the carrier.
    private fun resultName(resultCode: Int): String = when (resultCode) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "RESULT_ERROR_GENERIC_FAILURE"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "RESULT_ERROR_NO_SERVICE"
        SmsManager.RESULT_ERROR_NULL_PDU -> "RESULT_ERROR_NULL_PDU"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "RESULT_ERROR_RADIO_OFF"
        5 -> "RESULT_ERROR_LIMIT_EXCEEDED"
        6 -> "RESULT_ERROR_FDN_CHECK_FAILURE"
        7 -> "RESULT_ERROR_SHORT_CODE_NOT_ALLOWED"
        8 -> "RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED"
        9 -> "RESULT_RADIO_NOT_AVAILABLE"
        10 -> "RESULT_NETWORK_REJECT"
        11 -> "RESULT_INVALID_ARGUMENTS"
        12 -> "RESULT_INVALID_STATE"
        13 -> "RESULT_NO_MEMORY"
        14 -> "RESULT_INVALID_SMS_FORMAT"
        15 -> "RESULT_SYSTEM_ERROR"
        16 -> "RESULT_MODEM_ERROR"
        17 -> "RESULT_NETWORK_ERROR"
        18 -> "RESULT_ENCODING_ERROR"
        19 -> "RESULT_INVALID_SMSC_ADDRESS"
        20 -> "RESULT_OPERATION_NOT_ALLOWED"
        21 -> "RESULT_INTERNAL_ERROR"
        22 -> "RESULT_NO_RESOURCES"
        23 -> "RESULT_CANCELLED"
        24 -> "RESULT_REQUEST_NOT_SUPPORTED"
        25 -> "RESULT_NO_BLUETOOTH_SERVICE"
        26 -> "RESULT_INVALID_BLUETOOTH_ADDRESS"
        27 -> "RESULT_BLUETOOTH_DISCONNECTED"
        28 -> "RESULT_UNEXPECTED_EVENT_STOP_SENDING"
        29 -> "RESULT_SMS_BLOCKED_DURING_EMERGENCY"
        30 -> "RESULT_SMS_SEND_RETRY_FAILED"
        31 -> "RESULT_REMOTE_EXCEPTION"
        32 -> "RESULT_NO_DEFAULT_SMS_APP"
        else -> "RESULT_UNKNOWN($resultCode)"
    }
}
