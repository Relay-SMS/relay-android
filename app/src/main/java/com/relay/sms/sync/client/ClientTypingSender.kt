/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.sync.SyncProtocol
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 71 — tablet typing send: the client-side analogue of the
 * desktop's debounced TypingSender, and of the phone's
 * [com.relay.sms.e2e.TypingIndicatorSender] — but a linked device
 * has no radio path of its own, so instead of a data SMS it sends
 * one `send_typing` frame to the hub (round 70, item 9 forwards
 * it as a 0x04 / 0x05 typing packet, gated on the conversation
 * existing, the peer being ENCRYPTED, and the phone's own typing
 * toggle). The debounce lives in the caller ([com.relay.sms.ui
 * .screens.thread.ThreadViewModel], shared with the phone path):
 * this class sends exactly one frame per call and answers nothing
 * — the phone replies to `send_typing` with NOTHING either way,
 * so the caller never waits for an answer.
 *
 * The frame carries the HUB conversation id (the protocol rule:
 * ids as decimal strings), resolved from the local id the same
 * way [ClientActionSender] resolves its actions. A conversation
 * with no hub id (not synced yet) sends nothing.
 */
@Singleton
class ClientTypingSender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
) {
    /**
     * Sends one `send_typing` frame for [localConversationId]
     * (START when [typing] is true, STOP when false). Returns
     * `true` when the frame went out on the live session, `false`
     * when the conversation has no hub id or the link is down.
     * A throw from the channel propagates to the caller, which
     * treats it as a failed send (the heartbeat retries).
     */
    suspend fun sendTyping(localConversationId: Long, typing: Boolean): Boolean {
        val hubId = conversationDao.findById(localConversationId)?.hubConversationId
            ?: return false
        return channel.send(
            ClientFrames.encodeSendTyping(SyncProtocol.SendTyping(hubId.toString(), typing)),
        )
    }
}

/**
 * Client mode — the Hilt entry point for [ClientTypingSender], for
 * callers that cannot take it as a constructor parameter
 * ([com.relay.sms.ui.screens.thread.ThreadViewModel] is at the
 * constructor-parameter cap). Resolved from the injected
 * application context, the same way `RecentReactionsStore` is
 * reached.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ClientTypingSenderEntryPoint {
    fun clientTypingSender(): ClientTypingSender
}
