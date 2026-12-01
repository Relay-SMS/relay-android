/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 70 — boot status check (Relay-to-Relay, data SMS): the
 * answer side. When a peer's phone boots, it asks "what did I
 * miss while I was off?" ([BootStatusRequestPacket]); this phone
 * answers with its current status, reusing the existing response
 * packets — no new response packet types:
 *
 * - Presence: a STOP ([PresencePacket.encode] with
 *   `viewing = false`) via [PresenceSender]. The requester's
 *   [PresenceManager] stamps last-seen from a STOP, so the
 *   requester's stale "Last seen last night" becomes the time of
 *   the confirmed response. STOP (never VIEWING): this handler
 *   has no access to whether our user is viewing the thread
 *   right now — the viewing state lives in the thread ViewModel
 *   — so the honest answer is "reachable now, not viewing".
 *   The timestamp is the last confirmed contact with the peer,
 *   which is the best signal available without a persisted
 *   "last viewed this thread" timestamp on this side; the read
 *   receipt below is the precise half of the answer.
 * - Read state: a fresh 0x07 receipt ([ReadReceiptSender]) whose
 *   "read up to" is the newest INCOMING message in the 1:1
 *   thread that has actually been marked read
 *   ([MessageDao.newestReadIncomingDate]). Deliberately NOT
 *   `max(now, newest incoming)`, the thread ViewModel's formula:
 *   that formula is valid there because the receipt goes out at
 *   mark-read time, when the user IS looking — here the user may
 *   never have opened the thread, so `now` would mark messages
 *   read that were never seen. The read flag is the truth; when
 *   nothing has been read yet, no receipt goes out at all.
 *
 * Toggle gating (both sides): a signal is reported only when the
 * request asked for it AND this phone's matching toggle is on —
 * presence needs
 * [com.relay.sms.domain.settings.EncryptionSettings.presenceIndicators],
 * read state needs
 * [com.relay.sms.domain.settings.EncryptionSettings.readReceipts].
 * Receiving the responses on the requester's side follows the
 * existing rules unchanged (presence receive is never gated —
 * round 72, sending-only; receipt receive is deliberately not
 * gated, like every other receipt — see [E2eHandshakeHandler]).
 *
 * The answer only goes to an encrypted 1:1 peer with a 1:1
 * conversation here: the requester only sends to such peers, and
 * this is the defence in depth (a request from a peer whose
 * session lapsed, or whose thread was deleted since, earns
 * silence, not a signal to a stranger). Blocked senders are
 * dropped by the caller ([E2eHandshakeHandler]), like every
 * other handshake packet.
 *
 * Round 71 — groups ([onGroupStatusRequest]): the same answer
 * for a group request ([GroupBootStatusRequestPacket]). The
 * group must resolve to a conversation here AND be fully
 * encrypted ([GroupEncryptionState.Encrypted]) AND the
 * requester must be one of its members — a request about a
 * group the requester is not in earns silence, not the group's
 * read state (a Relay peer who is not a member must not learn
 * how far the group has read). The responses reuse the
 * existing packets too, with one deliberate asymmetry:
 * - Read state: a fresh 0x08 GROUP receipt
 *   ([ReadReceiptSender.sendGroupReadReceipt]) for the group,
 *   with the same "newest READ incoming date" rule as 1:1 —
 *   now over the GROUP conversation — fanned out to every
 *   member, so each member's requester-side handler stamps
 *   the read state (and the per-member store) for the group.
 *   The receipt goes to every member, not just the requester:
 *   the group frame carries no single destination, and every
 *   member learning the read state is exactly what the live
 *   group receipt does.
 * - Presence: a 1:1 STOP to the requester ([PresenceSender]),
 *   the same packet as the 1:1 answer — it stamps the
 *   requester's 1:1 last-seen for this member when a 1:1 thread
 *   exists, and is dropped silently for a group-only member,
 *   exactly like a 1:1 STOP from a peer with no thread. Round
 *   72 — AND a group STOP ([PresenceSender.sendGroupPresence],
 *   the 0x0C frame) to every member: the requester's GROUP
 *   thread shows this member as last-seen there too. Same
 *   "reachable now, not viewing" honesty as the 1:1 STOP — a
 *   boot answer never claims viewing.
 *
 * Best-effort: a failed send is swallowed — the requester asked
 * once and will ask again on its next boot, so there is nothing
 * to retry here. [onStatusRequest] and [onGroupStatusRequest]
 * never throw; each returns `true` when at least one response
 * packet was accepted by the radio, `false` otherwise (no
 * thread, no session, both signals suppressed, nothing read
 * yet, or every send refused).
 */
@Singleton
class BootStatusResponder @Inject constructor(
    private val presenceSender: PresenceSender,
    private val readReceiptSender: ReadReceiptSender,
    private val conversationRepo: ConversationRepository,
    private val peers: E2ePeerRepository,
    private val messageDao: MessageDao,
    private val settings: AppSettingsSource,
    // Round 71 — the group answer: resolving a group id to its
    // conversation, and the encryption state that gates the answer.
    private val groupSessions: E2eGroupSessionManager,
    private val groupStateProvider: E2eGroupStateProvider,
) {
    /**
     * Answers one status request from [address]: a STOP presence
     * packet and/or a fresh read receipt, per the request's flags
     * and this phone's toggles (see the class KDoc). Returns
     * `true` when at least one response packet was accepted by
     * the radio. Never throws.
     */
    suspend fun onStatusRequest(
        address: String,
        request: BootStatusRequestPacket.Decoded,
    ): Boolean = runCatching { answer(address, request) }.getOrDefault(false)

    /**
     * Answers one GROUP status request from [address]: a STOP
     * presence packet to the requester and/or a fresh group read
     * receipt for the group, per the request's flags and this
     * phone's toggles (see the class KDoc). Returns `true` when
     * at least one response packet was accepted by the radio.
     * Never throws.
     */
    suspend fun onGroupStatusRequest(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean = runCatching { answerGroup(address, request) }.getOrDefault(false)

    /**
     * The answer pass: session + thread checks, then one
     * response packet per requested-and-enabled signal. A signal
     * whose send the radio refuses still leaves the other one
     * to go out — the two signals are independent.
     */
    private suspend fun answer(address: String, request: BootStatusRequestPacket.Decoded): Boolean {
        if (peers.state(address) != E2ePeerState.ENCRYPTED) return false
        val conversationId = runCatching {
            conversationRepo.findOneToOneConversationId(address)
        }.getOrNull() ?: return false
        val current = settings.hydratedOrNull() ?: AppSettings()
        val subId = current.sending.defaultSubId
        var answered = false
        if (request.presenceRequested && current.encryption.presenceIndicators) {
            val sent = runCatching {
                presenceSender.sendPresence(address, subId, viewing = false)
            }.getOrDefault(false)
            if (sent) answered = true
        }
        if (request.readRequested && current.encryption.readReceipts) {
            val readUpTo = runCatching {
                messageDao.newestReadIncomingDate(conversationId)
            }.getOrDefault(0L)
            if (readUpTo > 0L) {
                val sent = runCatching {
                    readReceiptSender.sendReadReceipt(address, subId, readUpTo)
                }.getOrDefault(false)
                if (sent) answered = true
            }
        }
        return answered
    }

    /**
     * The group answer pass: resolve the group ([groupTarget]),
     * then one response packet per requested-and-enabled signal
     * — the same two-signal shape as [answer], with the group
     * receipt in place of the 1:1 receipt. A signal whose send
     * the radio refuses still leaves the other one to go out.
     */
    private suspend fun answerGroup(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean {
        val target = groupTarget(address, request.groupIdHex) ?: return false
        val current = settings.hydratedOrNull() ?: AppSettings()
        val subId = current.sending.defaultSubId
        var answered = false
        if (request.presenceRequested && current.encryption.presenceIndicators) {
            val sent = runCatching {
                presenceSender.sendPresence(address, subId, viewing = false)
            }.getOrDefault(false)
            if (sent) answered = true
            // Round 72 — the group half: a group STOP to every
            // member, so the requester's group thread shows this
            // member as last-seen there too (the 1:1 STOP above
            // only stamps the 1:1 thread). Best-effort like the
            // 1:1 send: a refused group send still leaves the
            // other signals to go out.
            val groupSent = runCatching {
                presenceSender.sendGroupPresence(target.members, subId, viewing = false)
            }.getOrDefault(false)
            if (groupSent) answered = true
        }
        if (request.readRequested && current.encryption.readReceipts) {
            val readUpTo = runCatching {
                messageDao.newestReadIncomingDate(target.conversationId)
            }.getOrDefault(0L)
            if (readUpTo > 0L) {
                val sent = runCatching {
                    readReceiptSender.sendGroupReadReceipt(target.members, subId, readUpTo)
                }.getOrDefault(false)
                if (sent) answered = true
            }
        }
        return answered
    }

    /**
     * The group a status request asks about: the requester must
     * hold a live session, the group id must resolve to a
     * conversation here, the requester must be one of its
     * members, and the group must be fully encrypted — anything
     * else earns silence (see the class KDoc). Null when any
     * check fails; a lookup that throws reads as a failed check.
     */
    private suspend fun groupTarget(address: String, groupIdHex: String): GroupTarget? {
        if (peers.state(address) != E2ePeerState.ENCRYPTED) return null
        val conversationId = runCatching {
            groupSessions.conversationIdForGroup(groupIdHex, members = null)
        }.getOrNull() ?: return null
        val conversation = runCatching {
            conversationRepo.findById(conversationId)
        }.getOrNull() ?: return null
        val members = conversation.addresses.map { it.raw }
        val requesterIsMember = address.canonicalPhone() in members.map { it.canonicalPhone() }
        val encrypted = runCatching {
            groupStateProvider.groupState(members)
        }.getOrNull() == GroupEncryptionState.Encrypted
        return if (requesterIsMember && encrypted) GroupTarget(conversationId, members) else null
    }

    /** A resolved group status target: where to read, and who the receipt fans out to. */
    private data class GroupTarget(
        /** The group conversation id (for the read watermark). */
        val conversationId: Long,
        /** The thread's member addresses (the receipt's fan-out list). */
        val members: List<String>,
    )
}
