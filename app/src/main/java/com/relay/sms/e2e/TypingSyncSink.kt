/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Round 66 — the seam between the E2E receive path and the
 * device-link server: the hub forwards PEER typing state to
 * linked devices, so a tablet can display it.
 *
 * The interface lives in the E2E package (the consumer's side),
 * like the [com.relay.sms.sync.E2eSyncSource] seam lives in the
 * sync package: the implementation ([com.relay.sms.sync
 * .TypingSyncForwarder]) wraps the sync server, and the binding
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
interface TypingSyncSink {

    /**
     * Forwards one peer-typing state for [conversationId] from
     * [senderAddress] (the data-SMS origin address): [typing]
     * `true` is START / heartbeat, `false` is STOP.
     * [receivedAtMs] is the hub receipt time (epoch millis) —
     * informational only, carried on the frame as `t`; receivers
     * expire on their own clock.
     */
    suspend fun forwardTyping(
        conversationId: Long,
        senderAddress: String,
        typing: Boolean,
        receivedAtMs: Long,
    )
}
