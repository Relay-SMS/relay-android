/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

// The store, the retry sender, and their entry point live in
// one file (the ClientTypingSender shape) — the file-name
// rule is suppressed for the whole file.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.sync.client

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.direct.DirectExtrasManager
import com.relay.sms.direct.DirectExtrasPolicy
import com.relay.sms.sync.SyncProtocol
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct-state sync (2026-12-29) — the linked tablet's store
 * for the hub phone's per-peer direct-connection state (the
 * `direct_state` frames). Keyed by canonical peer address,
 * the same key the thread ViewModel already uses for the
 * hub's local snapshot, and held as the same
 * [DirectExtrasManager.DiagnosticStatus] shape with
 * `hubSynced` set — so the composer placeholder and the
 * Details direct-connection row render the hub's state
 * through the exact phone code paths, strings included.
 *
 * The hub is the source of truth: every frame replaces its
 * peer's entry wholesale, a `direct_enabled: false` frame
 * hides the row, and [clear] on a fresh sync run drops the
 * whole map so a peer the hub no longer reports (no longer
 * encrypted, conversation gone) cannot keep a stale
 * connected state — the snapshot after the run re-fills the
 * known set. Nothing is persisted: a restarted tablet
 * learns the state from the next sync, like presence.
 */
@Singleton
class ClientDirectStateStore @Inject constructor() {

    private val statesState =
        MutableStateFlow<Map<String, DirectExtrasManager.DiagnosticStatus>>(
            emptyMap(),
        )

    /** Hub direct state by canonical peer address. */
    val states: StateFlow<Map<String, DirectExtrasManager.DiagnosticStatus>> =
        statesState.asStateFlow()

    /**
     * Applies one `direct_state` frame. An unknown future
     * state value is ignored (the entry keeps its last known
     * state) rather than guessed at.
     */
    fun apply(frame: SyncProtocol.DirectState, nowMs: Long) {
        val status = directStatusFromFrame(frame, nowMs) ?: return
        val canonical = frame.address.canonicalPhone()
        if (canonical.isEmpty()) return
        statesState.update { it + (canonical to status) }
    }

    /** Drops every entry — a fresh sync run re-fills the set. */
    fun clear() {
        statesState.value = emptyMap()
    }
}

/**
 * One `direct_state` frame → the diagnostic snapshot the
 * thread UI renders. Pure, so it is unit-tested. Null for a
 * state value this build does not know. `reconnecting`
 * lands as DISCONNECTED with the retry-after bound counted
 * from receipt ([nowMs] + the frame's seconds) — the
 * Details row's existing mapping reads that back as
 * "Reconnecting in N min" and counts it down. The sparse
 * fields are honest about their source: the frame carries
 * no attempt diagnostics, so the bottom-of-Details readout
 * names the hub phone instead of inventing a local attempt.
 */
internal fun directStatusFromFrame(
    frame: SyncProtocol.DirectState,
    nowMs: Long,
): DirectExtrasManager.DiagnosticStatus? {
    val state = when (frame.state) {
        SyncProtocol.DirectState.CONNECTED ->
            DirectExtrasPolicy.ConnectionState.CONNECTED
        SyncProtocol.DirectState.CONNECTING ->
            DirectExtrasPolicy.ConnectionState.CONNECTING
        SyncProtocol.DirectState.NOT_CONNECTED,
        SyncProtocol.DirectState.RECONNECTING,
        -> DirectExtrasPolicy.ConnectionState.DISCONNECTED
        else -> return null
    }
    val retryAfterMs = if (
        frame.state == SyncProtocol.DirectState.RECONNECTING &&
        frame.retryAfterSeconds != null &&
        frame.retryAfterSeconds > 0L
    ) {
        nowMs + frame.retryAfterSeconds * 1_000L
    } else {
        0L
    }
    return DirectExtrasManager.DiagnosticStatus(
        state = state,
        directEnabled = frame.directEnabled,
        clientMode = true,
        hubSynced = true,
        lastEvent = "Direct state from hub phone",
        lastEventAtMs = nowMs,
        retryAfterMs = retryAfterMs,
        networkNow = "Hub phone",
    )
}

/**
 * Direct-state sync — the linked tablet's manual Retry
 * connection tap: one `direct_retry` frame to the hub,
 * which runs its own manual retry path (30-second floor and
 * every other guard) and answers `action_result`; the
 * resulting state follows as `direct_state` frames. The
 * frame carries the HUB conversation id (the protocol rule:
 * ids as decimal strings), resolved from the local id the
 * same way [ClientTypingSender] resolves its frames. A
 * conversation with no hub id (not synced yet) sends
 * nothing.
 */
@Singleton
class ClientDirectRetrySender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
) {
    /**
     * Sends one `direct_retry` for [localConversationId] /
     * [address]. Returns `true` when the frame went out on
     * the live session, `false` when the conversation has no
     * hub id or the link is down.
     */
    suspend fun sendDirectRetry(
        localConversationId: Long,
        address: String,
    ): Boolean {
        val hubId = conversationDao.findById(localConversationId)
            ?.hubConversationId ?: return false
        return channel.send(
            ClientFrames.encodeDirectRetry(
                SyncProtocol.DirectRetry(
                    conversationId = hubId.toString(),
                    address = address.canonicalPhone(),
                ),
            ),
        )
    }
}

/**
 * Client mode — the Hilt entry point for the direct-state
 * store + retry sender, for callers that cannot take them
 * as constructor parameters (the thread ViewModel is at the
 * constructor-parameter cap), the [ClientTypingSender]
 * shape.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ClientDirectStateEntryPoint {
    fun clientDirectStateStore(): ClientDirectStateStore
    fun clientDirectRetrySender(): ClientDirectRetrySender
}
