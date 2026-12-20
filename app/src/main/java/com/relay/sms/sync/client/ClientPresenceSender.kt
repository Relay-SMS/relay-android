/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.e2e.PresencePolicy
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceState
import com.relay.sms.sync.SyncProtocol
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 72 — tablet presence send: the client-side analogue of
 * the phone's [com.relay.sms.e2e.PresenceSender] — but a linked
 * device has no radio path of its own, so instead of a data SMS
 * it sends one `send_presence` frame to the hub (the hub
 * forwards it as a 0x06 presence packet, gated on the
 * conversation existing, being 1:1, the peer being ENCRYPTED,
 * and the phone's own presence toggle). The debounce lives in
 * the caller ([com.relay.sms.ui.screens.thread.ThreadViewModel],
 * shared with the phone path): this class sends exactly one
 * frame per call and answers nothing — the phone replies to
 * `send_presence` with NOTHING either way, so the caller never
 * waits for an answer.
 *
 * The frame carries the HUB conversation id (the protocol rule:
 * ids as decimal strings), resolved from the local id the same
 * way [ClientTypingSender] resolves its frames, plus the
 * sender's time `t` (epoch millis, informational only — the
 * phone forwards immediately and the receiver expires on its
 * own clock). A conversation with no hub id (not synced yet)
 * sends nothing.
 */
@Singleton
class ClientPresenceSender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
) {
    // Flap-grace STOPs held by this singleton (2026-12-18),
    // mirroring the hub PresenceSender: leaving a tablet
    // thread clears its ViewModel, so a grace held there
    // never survived to cancel on a quick return.
    internal var stopGraceMs: Long = PresencePolicy.STOP_GRACE_MS
    private val pendingStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingStops = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    private val heldSignals =
        java.util.concurrent.ConcurrentHashMap<Long, PresenceSignal>()

    /** Cancels a held STOP (quick return to the thread). */
    fun cancelPendingStop(localConversationId: Long) {
        heldSignals.remove(localConversationId)
        pendingStops.remove(localConversationId)?.cancel()
    }

    /**
     * Holds an away packet for the flap grace, synchronously.
     * A second hold updates the read claim (latest wins)
     * without extending the grace.
     */
    fun scheduleStop(
        localConversationId: Long,
        signal: PresenceSignal = PresenceSignal(PresenceState.Away),
    ): Boolean {
        heldSignals.compute(localConversationId) { _, existing ->
            val away = signal.copy(state = PresenceState.Away)
            if (existing == null || away.readUpToMs >= existing.readUpToMs) {
                away
            } else {
                existing
            }
        }
        pendingStops.computeIfAbsent(localConversationId) {
            pendingStopScope.launch {
                delay(stopGraceMs)
                pendingStops.remove(localConversationId)
                val latest = heldSignals.remove(localConversationId)
                    ?: PresenceSignal(PresenceState.Away)
                runCatching { sendPresence(localConversationId, latest) }
            }
        }
        return true
    }

    /**
     * Sends one `send_presence` frame for [localConversationId]
     * (VIEWING when [viewing] is true, STOP when false).
     * Returns `true` when the frame went out on the live
     * session, `false` when the conversation has no hub id or
     * the link is down. A throw from the channel propagates to
     * the caller, which treats it as a failed send (the
     * heartbeat retries).
     */
    suspend fun sendPresence(
        localConversationId: Long,
        viewing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = sendPresence(
        localConversationId,
        PresenceSignal.of(viewing),
        nowMs,
    )

    /** State + read-claim form of [sendPresence]. */
    suspend fun sendPresence(
        localConversationId: Long,
        signal: PresenceSignal,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        cancelPendingStop(localConversationId)
        val hubId = conversationDao.findById(localConversationId)?.hubConversationId
            ?: return false
        return channel.send(
            ClientFrames.encodeSendPresence(
                SyncProtocol.SendPresence(
                    conversationId = hubId.toString(),
                    viewing = signal.viewing,
                    t = nowMs,
                    state = signal.state.wireName,
                    readUpTo = signal.readUpToMs.takeIf { it > 0L },
                    e2eMessageId = signal.e2eMessageId,
                ),
            ),
        )
    }
}

/**
 * Client mode — the Hilt entry point for [ClientPresenceSender],
 * for callers that cannot take it as a constructor parameter
 * ([com.relay.sms.ui.screens.thread.ThreadViewModel] is at the
 * constructor-parameter cap). Resolved from the injected
 * application context, the same way `RecentReactionsStore` is
 * reached.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ClientPresenceSenderEntryPoint {
    fun clientPresenceSender(): ClientPresenceSender
}
