/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.E2eGroupLeaveDao
import com.relay.sms.data.local.db.dao.E2eNoticeDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.domain.model.PhoneAddress
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Group Leave landing + rejoin: remaining members keep the group
 * name and full local history in the reduced group; a former
 * leaver added back via Add rejoins with fresh sender keys, the
 * archived thread unarchives/merges, and messages sent while out
 * are never resent. Split from [E2eGroupSessionManager] (size).
 */
@Singleton
class E2eGroupRejoinManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val groupSessions: E2eGroupSessionManager,
    private val groupKeys: E2eGroupSenderKeyStore,
    private val sendManager: E2eSendManager,
    private val conversationDao: ConversationDao,
    private val notices: E2eNoticeStore,
    private val groupLeaves: E2eGroupLeaveDao,
    private val messageDao: MessageDao,
    private val noticeDao: E2eNoticeDao,
) {
    /**
     * Exact local conversation for a thread address set (canonical
     * compare), including archived rows. Null when none exists.
     */
    suspend fun exactConversationId(threadAddresses: List<String>): Long? {
        val wanted = E2eGroupWireFormat.canonicalMembers(threadAddresses)
        return conversationDao.snapshotAllNonVault().firstOrNull { conv ->
            E2eGroupWireFormat.canonicalMembers(
                PhoneAddress.list(conv.addressesCsv).map { it.normalized },
            ) == wanted
        }?.id
    }

    /**
     * Moves every message and notice from [fromId] into [toId],
     * carries the group name when the target has none, then deletes
     * the source row. Full local history survives in the target.
     */
    suspend fun mergeConversationInto(fromId: Long, toId: Long) {
        if (fromId == toId) return
        val from = conversationDao.findById(fromId)
        val to = conversationDao.findById(toId)
        messageDao.reparentMessages(fromId, toId)
        noticeDao.reparentNotices(fromId, toId)
        if (!from?.customName.isNullOrBlank() && to?.customName.isNullOrBlank()) {
            conversationDao.setCustomName(toId, from?.customName)
        }
        conversationDao.delete(fromId)
    }

    /**
     * Remaining-member Leave landing: the reduced group keeps the
     * group name and the FULL local history. When no reduced thread
     * exists yet the old row is retargeted to the reduced set (same
     * id, name and history, unarchived); when a separate reduced
     * thread already exists the old history merges into it.
     * Returns the reduced conversation id.
     */
    suspend fun landReducedGroup(
        oldConversationId: Long?,
        reducedMembers: List<String>,
        own: String,
    ): Long? {
        val reducedThread = reducedMembers.filter { it != own }
        val existing = exactConversationId(reducedThread)
        return when {
            existing != null && existing != oldConversationId -> {
                if (oldConversationId != null) {
                    mergeConversationInto(oldConversationId, existing)
                }
                existing
            }
            oldConversationId != null -> {
                conversationDao.retargetGroup(
                    oldConversationId,
                    reducedThread.joinToString(";"),
                )
                oldConversationId
            }
            else -> groupSessions.resolveConversationId(reducedMembers)
        }
    }

    /**
     * Rejoin landing (initiator and every receiver): the full-set
     * thread ends up holding the reduced group's history and name.
     * The leaver's archived row unarchives in place (pre-leave
     * history kept; messages sent while out are never resent);
     * a remaining member's reduced row retargets back to the full
     * set, or merges into an already-created full-set row.
     */
    private suspend fun landRejoinedGroup(
        members: List<String>,
        leaver: String,
        own: String,
        rejoinedAt: Long,
    ): Long? {
        val fullThread = members.filter { it != own }
        val reduced = members.filter { it != leaver }
        val reducedThread = reduced.filter { it != own }
        val fullId = exactConversationId(fullThread)
        val reducedId = if (reduced.size >= 3) {
            exactConversationId(reducedThread)
        } else {
            exactConversationId(reducedThread)
        }
        val landed = when {
            fullId != null && reducedId != null && fullId != reducedId -> {
                // Remaining member who already created the full-set
                // row via Add: reduced history/name merge into it.
                // Leaver: reducedId is their 1:1/other thread only
                // when reduced < 3 — never merge that in.
                if (own != leaver && reduced.size >= 3) {
                    mergeConversationInto(reducedId, fullId)
                }
                fullId
            }
            fullId != null -> fullId
            reducedId != null && own != leaver -> {
                conversationDao.retargetGroup(reducedId, fullThread.joinToString(";"))
                reducedId
            }
            else -> groupSessions.resolveConversationId(members)
        }
        if (landed != null) {
            val row = conversationDao.findById(landed)
            if (row != null && (row.groupLeftAt != null || row.archived)) {
                conversationDao.retargetGroup(landed, fullThread.joinToString(";"))
            }
            notices.record(
                landed,
                E2eNoticeKind.GROUP_MEMBER_REJOINED,
                rejoinedAt,
                subject = leaver,
            )
        }
        return landed
    }

    /** Fresh own sender key for [members], distributed to every other member. */
    private suspend fun rotateAndDistributeOwnKey(
        members: List<String>,
        subId: Int?,
        now: Long,
    ) {
        val own = groupSessions.ownNumber() ?: return
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(members)
        val current = groupKeys.ownCurrentKey(groupId, own)
        groupKeys.storeOwnKey(
            groupId = groupId,
            ownAddress = own,
            keyId = E2eGroupWireFormat.generateKeyId(),
            key = E2eGroupWireFormat.generateSenderKey(),
            members = members,
            generation = (current?.generation ?: 0) + 1,
            ownCurveKeyB64 = null,
            now = now,
        )
        groupSessions.distributeOwnKey(members, subId, now)
    }

    /**
     * A remaining member re-added the former leaver (Add creates the
     * full-set thread; the first send lands here): authenticated
     * rejoin notice to every other member, tombstone cleared,
     * history/name landed, fresh sender key distributed. Refused
     * (false) when we are the leaver — nobody rejoins themselves —
     * or any member cannot understand the rejoin notice yet.
     */
    @Suppress("ReturnCount")
    suspend fun initiateRejoinIfEligible(
        memberAddresses: List<String>,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val members = groupSessions.resolveMemberList(memberAddresses) ?: return false
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(members)
        val tombstone = groupLeaves.find(groupId) ?: return false
        val own = groupSessions.ownNumber() ?: return false
        if (own == tombstone.leaverAddress || own !in members) return false
        val others = members.filter { it != own }
        val allCapable = others.all { member ->
            runCatching { peers.laterCapabilityFlags(member).groupRejoinCapable }
                .getOrDefault(false)
        }
        if (!allCapable) return false
        val rejoin = E2eGroupLeaveMessage.Rejoin(
            groupId,
            members,
            tombstone.leaverAddress,
            now,
        )
        val json = E2eGroupLeaveMessage.encodeRejoin(rejoin)
        for (member in others) {
            // Compact binary notice (flags2 bit 3) per member,
            // like the leave notice.
            val compactBinary = runCatching {
                peers.laterCapabilityFlags(member).compactBinaryCapable
            }.getOrDefault(false)
            val payload = if (compactBinary) {
                E2eGroupLeaveMessage.encodeRejoinBinary(rejoin)
                    ?: json.toByteArray(Charsets.UTF_8)
            } else {
                json.toByteArray(Charsets.UTF_8)
            }
            if (sendManager.sendGroupLeaveBytes(member, payload, now, subId) !is Outcome.Success) {
                return false
            }
        }
        groupLeaves.delete(groupId)
        landRejoinedGroup(members, tombstone.leaverAddress, own, now)
        rotateAndDistributeOwnKey(members, subId, now)
        return true
    }

    /**
     * Authenticated rejoin notice received (Olm decrypt is the
     * auth). Only a remaining member may re-add the leaver; the
     * notice must postdate the leave, so a replay after a second
     * leave is rejected. Clears the tombstone, lands history/name
     * (leaver: archived thread unarchives), fresh own key to all.
     */
    @Suppress("ReturnCount")
    suspend fun onRejoinReceived(
        senderAddress: String,
        plaintext: String,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean = onRejoinReceivedBytes(
        senderAddress,
        plaintext.toByteArray(Charsets.UTF_8),
        subId,
        now,
    )

    @Suppress("ReturnCount")
    suspend fun onRejoinReceivedBytes(
        senderAddress: String,
        plaintext: ByteArray,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val rejoin = E2eGroupLeaveMessage.decodeRejoinBytes(plaintext) ?: return false
        val sender = senderAddress.canonicalPhone()
        val own = groupSessions.ownNumber() ?: return false
        if (sender !in rejoin.members || own !in rejoin.members) return false
        if (sender == rejoin.leaver) return false
        if (rejoin.rejoinedAt > now + REJOIN_FUTURE_SKEW_MS) return false
        val tombstone = groupLeaves.find(rejoin.groupId) ?: return false
        if (tombstone.leaverAddress != rejoin.leaver) return false
        if (rejoin.rejoinedAt <= tombstone.leftAt) return false
        groupLeaves.delete(rejoin.groupId)
        landRejoinedGroup(rejoin.members, rejoin.leaver, own, rejoin.rejoinedAt)
        rotateAndDistributeOwnKey(rejoin.members, subId, now)
        return true
    }

    private companion object {
        const val REJOIN_FUTURE_SKEW_MS: Long = 24L * 60 * 60 * 1000
    }
}
