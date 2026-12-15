/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Why a presence/typing signal did not go out (2026-12-14:
 * Kristin's presence AND typing stopped reaching peers while
 * theirs reached her — every refusal in the send path was
 * silent, so "gate closed" and "radio/carrier dropped it"
 * looked identical from outside). Pure logic so the reason
 * precedence is unit-testable; the thread ViewModel logs the
 * verdict into the toggle-only thread diagnostics ring, and
 * only when the reason changes, so a refused heartbeat cannot
 * flood the ring.
 *
 * Receiving a peer's presence proves the session is ENCRYPTED
 * (the header display carries the same gate), so when both
 * signals fail outbound while inbound works, the suspects
 * narrow to the shared outbound gates below — Carrier-safe
 * (which a fresh carrier notice re-enables silently), the
 * timed automatic-traffic pause, or the outbound data SMS
 * itself ([SEND_REFUSED] / accepted-but-never-arrived).
 */
object SignalGatePolicy {

    /** The named verdict for one signal send attempt. */
    enum class Reason {
        /** Gate open and the sender accepted the packet. */
        SENT,

        /** No conversation row hydrated yet. */
        NO_CONVERSATION,

        /** Blocked / Vault / left thread: presence never pings. */
        THREAD_CLOSED,

        /** The signal's own toggle is off. */
        TOGGLE_OFF,

        /** Carrier-safe mode is on (a fresh notice re-enables it). */
        CARRIER_SAFE,

        /** No live E2E session (or group not encrypted). */
        NOT_ENCRYPTED,

        /** The timed automatic-traffic carrier pause is running. */
        CARRIER_COOLDOWN,

        /** Gate open, but the sender/radio refused the packet. */
        SEND_REFUSED,
    }

    /**
     * The gate verdict before a send is attempted, or null when
     * the gate is open. Precedence mirrors the ViewModel's
     * canSend checks, with the sender-side cooldown last: it is
     * the one gate the ViewModel's own check does not read.
     */
    fun gateReason(
        hasConversation: Boolean,
        threadClosed: Boolean,
        toggleOn: Boolean,
        carrierSafeMode: Boolean,
        encrypted: Boolean,
        cooldownUntilMs: Long,
        nowMs: Long,
    ): Reason? = when {
        !hasConversation -> Reason.NO_CONVERSATION
        threadClosed -> Reason.THREAD_CLOSED
        !toggleOn -> Reason.TOGGLE_OFF
        carrierSafeMode -> Reason.CARRIER_SAFE
        !encrypted -> Reason.NOT_ENCRYPTED
        cooldownUntilMs > nowMs -> Reason.CARRIER_COOLDOWN
        else -> null
    }

    /** The full verdict once a send was attempted. */
    fun outcomeReason(gateReason: Reason?, sent: Boolean): Reason =
        gateReason ?: if (sent) Reason.SENT else Reason.SEND_REFUSED
}
