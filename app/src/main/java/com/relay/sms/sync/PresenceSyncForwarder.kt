/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceSyncSink
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 69 — the [PresenceSyncSink] backed by the LAN server: one
 * peer-presence state becomes one `presence` frame, broadcast to
 * every authenticated session. The mirror of
 * [TypingSyncForwarder] (round 66).
 *
 * The forwarder builds the frame (the hub conversation id as a
 * decimal string, the sender's canonical address, the hub receipt
 * time as `t`) and hands it to [SyncServer.broadcastPresence],
 * which is itself a no-op when the server is not running. The
 * whole forward is wrapped in [runCatching]: the E2E receive path
 * must never see a throw from here — a linked device that misses
 * a VIEWING shows nothing until the next heartbeat, and a missed
 * STOP expires on its own clock, so a failed forward is invisible,
 * not fatal.
 *
 * The sender is canonicalised here ([canonicalPhone]), unlike
 * typing (where the client canonicalises): the presence frame's
 * contract is the canonical peer address, so a linked device can
 * match the sender against its synced conversation addresses
 * without re-deriving the form.
 *
 * Lives in the sync package (the server's side) and imports the
 * E2E interface — the same direction as
 * [com.relay.sms.sync.client.ClientMirror]'s E2E import, so no
 * new package direction is introduced.
 */
@Singleton
class PresenceSyncForwarder @Inject constructor(
    private val server: SyncServer,
) : PresenceSyncSink {

    override suspend fun forwardPresence(
        conversationId: Long,
        senderAddress: String,
        viewing: Boolean,
        receivedAtMs: Long,
    ) {
        forwardPresence(
            conversationId,
            senderAddress,
            PresenceSignal.of(viewing),
            receivedAtMs,
        )
    }

    override suspend fun forwardPresence(
        conversationId: Long,
        senderAddress: String,
        signal: PresenceSignal,
        receivedAtMs: Long,
    ) {
        runCatching {
            server.broadcastPresence(
                SyncProtocol.Presence(
                    conversationId = conversationId.toString(),
                    sender = senderAddress.canonicalPhone(),
                    viewing = signal.viewing,
                    t = receivedAtMs,
                    state = signal.state.wireName,
                    readUpTo = signal.readUpToMs.takeIf { it > 0L },
                    e2eMessageId = signal.e2eMessageId,
                ),
            )
        }
    }
}
