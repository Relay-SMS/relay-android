/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 69 — the seam between the E2E receive path and the
 * device-link server: the hub forwards PEER presence state to
 * linked devices, so a tablet can display it. The mirror of
 * [TypingSyncSink] (round 66), same shape, same contract.
 *
 * The interface lives in the E2E package (the consumer's side),
 * like the [com.relay.sms.sync.E2eSyncSource] seam lives in the
 * sync package: the implementation ([com.relay.sms.sync
 * .PresenceSyncForwarder]) wraps the sync server, and the binding
 * lives in the DI module — so the handler depends on this
 * interface only, never on the sync server itself, and no
 * dependency cycle can form (the server's own E2E seam never
 * points back at the handler).
 *
 * Best-effort by contract: an implementation must never throw
 * into the E2E receive path (the server may be down, or have no
 * sessions — both are silent no-ops, not errors), and the hub's
 * own display path runs independently of it.
 */
interface PresenceSyncSink {

    /**
     * Forwards one peer-presence state for [conversationId] from
     * [senderAddress] (the data-SMS origin address): [viewing]
     * `true` is VIEWING / heartbeat, `false` is STOP.
     * [receivedAtMs] is the hub receipt time (epoch millis) —
     * informational only, carried on the frame as `t`; receivers
     * expire on their own clock.
     */
    suspend fun forwardPresence(
        conversationId: Long,
        senderAddress: String,
        viewing: Boolean,
        receivedAtMs: Long,
    )

    /**
     * State + read-claim form: forwards the peer's full
     * [PresenceSignal] (bottom/scrolled/away and its read
     * watermark) so linked devices derive live Read and
     * durable reads exactly like the hub. Defaults to the
     * viewing-only form for implementations that predate it.
     */
    suspend fun forwardPresence(
        conversationId: Long,
        senderAddress: String,
        signal: PresenceSignal,
        receivedAtMs: Long,
    ) {
        forwardPresence(conversationId, senderAddress, signal.viewing, receivedAtMs)
    }
}
