/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.e2e.TypingSyncSink
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 66 — the [TypingSyncSink] backed by the LAN server: one
 * peer-typing state becomes one `typing` frame, broadcast to
 * every authenticated session.
 *
 * The forwarder builds the frame (the hub conversation id as a
 * decimal string, the sender address as received — the client
 * canonicalises it, like the phone's group path does) and hands
 * it to [SyncServer.broadcastTyping], which is itself a no-op
 * when the server is not running. The whole forward is wrapped
 * in [runCatching]: the E2E receive path must never see a throw
 * from here — a linked device that misses a START shows nothing
 * until the next heartbeat, and a missed STOP expires on its own
 * 10 s clock, so a failed forward is invisible, not fatal.
 *
 * Lives in the sync package (the server's side) and imports the
 * E2E interface — the same direction as
 * [com.relay.sms.sync.client.ClientMirror]'s E2E import, so no
 * new package direction is introduced.
 */
@Singleton
class TypingSyncForwarder @Inject constructor(
    private val server: SyncServer,
) : TypingSyncSink {

    override suspend fun forwardTyping(
        conversationId: Long,
        senderAddress: String,
        typing: Boolean,
        receivedAtMs: Long,
    ) {
        runCatching {
            server.broadcastTyping(
                SyncProtocol.Typing(
                    conversationId = conversationId.toString(),
                    sender = senderAddress,
                    typing = typing,
                    t = receivedAtMs,
                ),
            )
        }
    }
}
