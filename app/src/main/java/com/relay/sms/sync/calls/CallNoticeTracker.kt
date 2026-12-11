/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.calls

import com.relay.sms.data.local.db.entity.E2eNoticeKind
import javax.inject.Inject
import javax.inject.Singleton

/** One finished call, ready to record as an in-thread notice pill. */
data class CompletedCall(
    val kind: E2eNoticeKind,
    val number: String,
    /** Ring/dial start — the pill's position in the thread and its dedupe key. */
    val startMs: Long,
    /** Talk seconds; only set when the answer moment is known (incoming). */
    val durationSec: Long?,
) {
    /** Subject encoding: dedupe key + duration, synced to linked devices. */
    val subject: String get() = "call:$startMs:${durationSec ?: -1}"
}

/** Duration seconds from a call notice subject, or null when absent/unknown. */
fun callNoticeDurationSec(subject: String?): Long? =
    subject?.split(":")?.getOrNull(2)?.toLongOrNull()?.takeIf { it >= 0 }

/** "2:34" / "1:02:03" talk-duration label for a call pill. */
fun formatCallDuration(durationSec: Long): String {
    val h = durationSec / 3600
    val m = (durationSec % 3600) / 60
    val s = durationSec % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}

/**
 * Turns [CallEvent] transitions into [CompletedCall]s for the
 * in-thread call-history pills:
 * - ringing → ended (never answered): missed. Declined vs missed
 *   is not distinguishable from telephony state, so no declined pill.
 * - ringing → active → ended: incoming, duration answer → end.
 * - dialing → ended: outgoing, no duration (Android reports no
 *   answer moment, so dial → end would count ringing as talk).
 *
 * The platform reports no number for outgoing calls; a dial placed
 * through Relay reports its number via [noteOutgoingDial] and the
 * next dialing transition adopts it (within [PENDING_DIAL_WINDOW_MS]).
 * An outgoing call with no known number records nothing — there is
 * no thread to put it in.
 */
@Singleton
class CallNoticeTracker @Inject constructor() {

    private var ringingNumber: String = ""
    private var ringingSinceMs: Long = 0L
    private var activeSinceMs: Long = 0L
    private var dialingNumber: String = ""
    private var dialingSinceMs: Long = 0L
    private var pendingDialNumber: String = ""
    private var pendingDialMs: Long = 0L

    /** A dial placed through Relay: remember who it was to. */
    @Synchronized
    fun noteOutgoingDial(number: String, nowMs: Long) {
        pendingDialNumber = number.trim()
        pendingDialMs = nowMs
    }

    /** Feeds one transition; returns the finished call, if this ended one. */
    @Synchronized
    fun onEvent(event: CallEvent): CompletedCall? = when (event) {
        is CallEvent.Ringing -> {
            ringingNumber = event.number
            ringingSinceMs = event.timestampMs
            activeSinceMs = 0L
            null
        }
        is CallEvent.Active -> {
            activeSinceMs = event.timestampMs
            if (ringingNumber.isBlank()) ringingNumber = event.number
            null
        }
        is CallEvent.Dialing -> {
            dialingSinceMs = event.timestampMs
            dialingNumber = event.number.ifBlank {
                if (event.timestampMs - pendingDialMs in 0..PENDING_DIAL_WINDOW_MS) {
                    pendingDialNumber
                } else {
                    ""
                }
            }
            pendingDialNumber = ""
            null
        }
        is CallEvent.Ended -> finish(event)
    }

    private fun finish(event: CallEvent.Ended): CompletedCall? {
        val completed = when {
            dialingSinceMs > 0L -> CompletedCall(
                kind = E2eNoticeKind.CALL_OUTGOING,
                number = dialingNumber.ifBlank { event.number },
                startMs = dialingSinceMs,
                durationSec = null,
            )
            ringingSinceMs > 0L && activeSinceMs > 0L -> CompletedCall(
                kind = E2eNoticeKind.CALL_INCOMING,
                number = ringingNumber.ifBlank { event.number },
                startMs = ringingSinceMs,
                durationSec = ((event.timestampMs - activeSinceMs) / 1000).coerceAtLeast(0),
            )
            ringingSinceMs > 0L -> CompletedCall(
                kind = E2eNoticeKind.CALL_MISSED,
                number = ringingNumber.ifBlank { event.number },
                startMs = ringingSinceMs,
                durationSec = null,
            )
            else -> null
        }
        ringingNumber = ""
        ringingSinceMs = 0L
        activeSinceMs = 0L
        dialingNumber = ""
        dialingSinceMs = 0L
        return completed?.takeIf { it.number.isNotBlank() }
    }

    companion object {
        const val PENDING_DIAL_WINDOW_MS: Long = 60_000L
    }
}
