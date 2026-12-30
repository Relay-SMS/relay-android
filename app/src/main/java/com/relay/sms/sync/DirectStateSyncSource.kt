/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.flow.Flow

/**
 * Direct-state sync (2026-12-29) — the seam between the sync
 * engine and the hub phone's per-peer direct (WebRTC extras)
 * connection state, the same shape as the other optional
 * engine seams ([NoteSyncSource], [StickerPackSyncSource]):
 * the sync package defines this contract and never sees the
 * direct manager, Room, or the peer store; the implementation
 * lives outside the sync package and maps the manager's
 * per-peer snapshot to [SyncProtocol.DirectState] frames.
 *
 * Only encrypted 1:1 peers appear — groups and non-Relay
 * peers have no direct state to show. The direct toggle off
 * is carried inside each frame (`direct_enabled: false`,
 * state `not_connected`), never by withholding frames, so a
 * linked device hides its row and clears a stale connected
 * state instead of keeping the last frame it saw.
 */
interface DirectStateSyncSource {

    /**
     * Every known encrypted 1:1 peer's current direct state —
     * the snapshot source for the `direct_state` frames sent
     * after every sync. A genuinely empty list means no
     * encrypted 1:1 peer is known; a failed read throws, so
     * the caller skips the snapshot instead of clearing a
     * linked device's state on a transient failure.
     */
    suspend fun directStates(): List<SyncProtocol.DirectState>

    /**
     * The live version of [directStates]: re-emits the full
     * set whenever any peer's state, the encrypted-peer set,
     * or the direct toggle changes. The engine diffs each
     * emission against what this session already sent, so
     * only changed peers cross the link, and a peer that
     * leaves the set is answered with a `direct_enabled:
     * false` tombstone.
     */
    fun observeDirectStates(): Flow<List<SyncProtocol.DirectState>>

    /**
     * Applies `direct_retry`: runs the hub's manual direct
     * retry for [address] in [conversationId] — the same path
     * as the phone's own Details Retry connection button, so
     * the 30-second manual floor and every other guard (direct
     * off, client mode, carrier-safe, blocked, peer not
     * capable, already connecting/connected) still apply and
     * one tap starts at most one offer. Answers `ok: true`
     * when the request was handed to that path (the resulting
     * state follows as `direct_state` frames; a guard refusal
     * inside the path reads as the state simply not moving,
     * exactly as on the phone), `ok: false` with
     * `unknown_conversation` when the conversation is not a
     * 1:1 thread for that address, or `not_one_to_one` /
     * `already_encrypted`'s inverse cases the caller maps —
     * see the implementation for the exact codes.
     */
    suspend fun retryDirect(conversationId: Long, address: String): ActionResult
}
