/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.repository.BlockedNumberRepository
import timber.log.Timber

/**
 * Round 73 — last active / presence (Relay-to-Relay, data SMS):
 * the receive side of the boot-ping fix — the last-viewed
 * frames ([LastViewedPacket], 0x0D, and [GroupLastViewedPacket],
 * 0x0E). Extracted from [E2eHandshakeHandler] because that file
 * is at Detekt's `LargeClass` ceiling: the handler decodes the
 * frames and delegates here, and this class owns the rest.
 *
 * A last-viewed frame is the second half of a boot answer: the
 * peer's STOP said "reachable, not viewing", and this frame
 * says WHEN they last viewed the thread. The receiver records
 * the REPORTED time as last-seen ([PresenceManager
 * .recordReportedLastSeen]), never the arrival time — the
 * whole point of the frame. The reported time only ever moves
 * the timestamp forward (see the manager), so a frame arriving
 * after a newer live signal changes nothing.
 *
 * No forward to linked devices: the live `presence` sync frame
 * carries a receipt-time `t` that receivers stamp with their
 * own clock (see `SYNC_PROTOCOL.md`), so forwarding the frame
 * would re-stamp the arrival time on the tablet and the
 * desktop — the bug, moved sideways. Linked devices learn the
 * corrected value from the next `presence_snapshot` backfill,
 * which reads the manager's map verbatim. The STOP that
 * travels with the frame is likewise not forwarded when it
 * answers our boot request (see [E2eHandshakeHandler]) —
 * there is nothing live to clear, and forwarding it would
 * stamp the arrival time there too.
 *
 * Best-effort, like the other presence branches: no message,
 * no notification, no notice, and a sender whose conversation
 * has no thread here is dropped silently, not an error. A null
 * manager (a hand-constructed handler in a test) drops the
 * same way. Blocked senders are dropped like every other
 * handshake packet. Returns `true` — the packet was ours —
 * even when dropped for lack of a conversation, like the
 * presence branch.
 */
internal class LastViewedReceiver(
    private val blockedRepo: BlockedNumberRepository,
    private val peerActivity: PeerActivityDeps,
    private val groupSessions: E2eGroupSessionManager,
    private val recorder: E2eFailureRecorder,
) {

    /** One 1:1 last-viewed frame from [address]: record the reported time as last-seen. */
    suspend fun handleLastViewed(address: String, viewedAtMs: Long): Boolean {
        if (isBlocked(address)) return false
        val manager = peerActivity.presenceManager
        val repo = peerActivity.conversationRepo
        if (manager != null && repo != null) {
            val conversationId = runCatching {
                repo.findOneToOneConversationId(address)
            }.getOrNull()
            if (conversationId != null) {
                manager.recordReportedLastSeen(conversationId, viewedAtMs)
            } else {
                Timber.i("E2E: last-viewed packet from %s has no 1:1 conversation", address)
            }
        }
        return true
    }

    /**
     * One group last-viewed frame from [address]: record the
     * reported time as that member's group last-seen. The
     * mirror of [handleLastViewed], with the group resolution
     * the group presence branch uses.
     */
    suspend fun handleGroupLastViewed(
        address: String,
        groupIdHex: String,
        viewedAtMs: Long,
    ): Boolean {
        if (isBlocked(address)) return false
        val manager = peerActivity.presenceManager
        if (manager != null) {
            val conversationId = runCatching {
                groupSessions.conversationIdForGroup(groupIdHex, members = null)
            }.getOrNull()
            if (conversationId != null) {
                manager.recordReportedGroupLastSeen(conversationId, address, viewedAtMs)
            } else {
                Timber.i(
                    "E2E: group last-viewed packet from %s has no group conversation",
                    address,
                )
            }
        }
        return true
    }

    /** The blocked-sender drop, shared by both frames (see [E2eHandshakeHandler.handlePresence]). */
    private suspend fun isBlocked(address: String): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return true
        }
        return false
    }
}
