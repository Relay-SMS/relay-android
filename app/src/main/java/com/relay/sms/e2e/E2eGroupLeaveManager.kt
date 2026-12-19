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
import com.relay.sms.data.local.db.entity.E2eGroupLeaveEntity
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.domain.model.PhoneAddress
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Group Leave, both kinds:
 * - Encrypted: authenticated pairwise notice to every remaining
 *   member (capability bit 7 required), tombstone, old thread
 *   archived/read-only, remaining members form the reduced group
 *   with fresh sender keys (leaver never receives them).
 * - Plain: no notice to anyone; thread content deleted locally,
 *   exact group blocked as a placeholder row, 1:1s unaffected,
 *   unblock restores receiving (history stays deleted).
 */
@Singleton
class E2eGroupLeaveManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val groupSessions: E2eGroupSessionManager,
    private val groupKeys: E2eGroupSenderKeyStore,
    private val sendManager: E2eSendManager,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val noticeDao: E2eNoticeDao,
    private val notices: E2eNoticeStore,
    private val groupLeaves: E2eGroupLeaveDao,
    private val mirror: ConversationMirror,
    private val rejoinManager: E2eGroupRejoinManager,
) {
    /** Leave an encrypted group. False = refused/failed, nothing marked left locally. */
    @Suppress("ReturnCount")
    suspend fun leaveEncrypted(
        conversationId: Long,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val conversation = conversationDao.findById(conversationId) ?: return false
        if (conversation.groupLeftAt != null || conversation.groupBlockedAt != null) return false
        val thread = PhoneAddress.list(conversation.addressesCsv).map { it.normalized }
        if (thread.size < 2) return false
        val members = groupSessions.resolveMemberList(thread) ?: return false
        val own = groupSessions.ownNumber() ?: return false
        if (own !in members) return false
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(members)
        if (groupLeaves.exists(groupId)) return false
        val others = members.filter { it != own }
        // Every remaining member must understand the notice; an
        // old build would placeholder it. Refuse plainly instead.
        val allCapable = others.all { member ->
            runCatching { peers.laterCapabilityFlags(member).groupLeaveCapable }
                .getOrDefault(false)
        }
        if (!allCapable) return false
        val leave = E2eGroupLeaveMessage.Leave(groupId, members, now)
        val json = E2eGroupLeaveMessage.encode(leave)
        for (member in others) {
            // Compact binary notice (flags2 bit 3) per member:
            // pairwise, so a member without the bit still gets
            // the JSON form while the rest get one segment.
            val compactBinary = runCatching {
                peers.laterCapabilityFlags(member).compactBinaryCapable
            }.getOrDefault(false)
            val payload = if (compactBinary) {
                E2eGroupLeaveMessage.encodeBinary(leave)
                    ?: json.toByteArray(Charsets.UTF_8)
            } else {
                json.toByteArray(Charsets.UTF_8)
            }
            if (sendManager.sendGroupLeaveBytes(member, payload, now, subId) !is Outcome.Success) {
                return false
            }
        }
        groupLeaves.insert(E2eGroupLeaveEntity(groupId, own, members.joinToString(";"), now))
        conversationDao.markGroupLeft(conversationId, now)
        notices.record(conversationId, E2eNoticeKind.GROUP_LEFT_SELF, now)
        groupKeys.deleteForGroup(groupId)
        return true
    }

    /** Authenticated leave notice received from [senderAddress] (Olm decrypt is the auth). */
    @Suppress("ReturnCount")
    suspend fun onLeaveReceived(
        senderAddress: String,
        plaintext: String,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean = onLeaveReceivedBytes(
        senderAddress,
        plaintext.toByteArray(Charsets.UTF_8),
        subId,
        now,
    )

    @Suppress("ReturnCount")
    suspend fun onLeaveReceivedBytes(
        senderAddress: String,
        plaintext: ByteArray,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val leave = E2eGroupLeaveMessage.decodeBytes(plaintext) ?: return false
        val leaver = senderAddress.canonicalPhone()
        val own = groupSessions.ownNumber() ?: return false
        if (leaver !in leave.members || own !in leave.members || leaver == own) return false
        if (groupLeaves.exists(leave.groupId)) return false
        // Sanity: not from the far future.
        if (leave.leftAt > now + FUTURE_SKEW_MS) return false
        val inserted = groupLeaves.insert(
            E2eGroupLeaveEntity(
                leave.groupId,
                leaver,
                leave.members.joinToString(";"),
                leave.leftAt,
            ),
        )
        if (inserted == -1L) return false
        val oldConversationId = groupSessions.resolveConversationId(leave.members)
        groupKeys.deleteForGroup(leave.groupId)
        val reduced = leave.members.filter { it != leaver }
        if (reduced.size >= 3) {
            // Remaining members keep the group name and the FULL
            // local history in the reduced group (retarget or
            // merge — never a fresh empty thread).
            val reducedId = rejoinManager.landReducedGroup(oldConversationId, reduced, own)
            if (reducedId != null) {
                notices.record(
                    reducedId,
                    E2eNoticeKind.GROUP_MEMBER_LEFT,
                    leave.leftAt,
                    subject = leaver,
                )
            }
            // Fresh sender key for the reduced group, distributed
            // only to remaining members.
            rotateOwnKey(reduced, now)
            groupSessions.distributeOwnKey(reduced, subId, now)
        } else if (reduced.size == 2) {
            val other = reduced.first { it != own }
            val oneToOneId = mirror.ensureGroupConversation(listOf(PhoneAddress.of(other)))
            if (oldConversationId != null && oldConversationId != oneToOneId) {
                rejoinManager.mergeConversationInto(oldConversationId, oneToOneId)
            }
            notices.record(
                oneToOneId,
                E2eNoticeKind.GROUP_MEMBER_LEFT,
                leave.leftAt,
                subject = leaver,
            )
        }
        return true
    }

    /** Authenticated rejoin notice (same payload type, v2 JSON). */
    suspend fun onRejoinReceived(
        senderAddress: String,
        plaintext: String,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean = rejoinManager.onRejoinReceived(senderAddress, plaintext, subId, now)

    suspend fun onRejoinReceivedBytes(
        senderAddress: String,
        plaintext: ByteArray,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean = rejoinManager.onRejoinReceivedBytes(senderAddress, plaintext, subId, now)

    private suspend fun rotateOwnKey(members: List<String>, now: Long) {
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
    }

    /** Plain group Leave: delete content, keep exact-group blocked placeholder. No notice sent. */
    suspend fun leavePlain(
        conversationId: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val conversation = conversationDao.findById(conversationId) ?: return false
        if (PhoneAddress.list(conversation.addressesCsv).size < 2) return false
        if (conversation.groupBlockedAt != null) return true
        messageDao.deleteAllForConversation(conversationId)
        noticeDao.deleteForConversation(conversationId)
        conversationDao.markGroupBlocked(conversationId, now)
        return true
    }

    /** Unblock a plain-left group: receiving resumes; deleted history is not restored. */
    suspend fun unblockPlain(conversationId: Long): Boolean {
        val conversation = conversationDao.findById(conversationId) ?: return false
        if (conversation.groupBlockedAt == null) return false
        conversationDao.clearGroupBlocked(conversationId)
        return true
    }

    private companion object {
        const val FUTURE_SKEW_MS: Long = 24L * 60 * 60 * 1000
    }
}
