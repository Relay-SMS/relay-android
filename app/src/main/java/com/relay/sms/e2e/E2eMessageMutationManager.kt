/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.mms.chunkedTransferMessageId
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.repository.BlockedNumberRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Edit/delete-for-everyone — the public entry point the UI and
 * the sync layer call to edit or delete one of our own encrypted
 * texts everywhere it went.
 *
 * A message qualifies only when it is ours, encrypted, identified
 * (it carries the stable UUID its key messages carried), and SENT
 * or DELIVERED. An edit requires a text with no attachments. A
 * delete may name identified media too: the media key message
 * carries the message UUID (`mid`), shared by every file/chunk
 * of one visible message, so grouped images, HD transfers and
 * stickers delete as one. An unstamped chunked transfer heals
 * its stamp from the chunk wire name ([healedRow]); ordinary
 * media sent before the UUID existed carries none and refuses
 * instead of guessing. There is no edit window. Delete is
 * cooperative: it removes Relay's copies, never screenshots
 * or exports.
 *
 * The mutation is dispatched FIRST — 1:1 over the pairwise
 * session, group as one sender-key fragment set fanned out to
 * every member — and applied locally only when every dispatch
 * was accepted. A partial group failure is reported as a failure
 * and the local row is left untouched: some members may already
 * have applied it, but the local state never claims a completeness
 * that did not happen, and retrying re-sends the same revision
 * (receivers treat a same-revision replay as idempotent).
 *
 * Capability is re-checked at mutation time, not just send time:
 * the peer (or every group member) must still be ENCRYPTED and
 * edit/delete-capable, or the mutation refuses — an unknown
 * payload type must never reach a build that would turn it into
 * a placeholder.
 */
@Singleton
class E2eMessageMutationManager @Inject constructor(
    private val messageDao: MessageDao,
    private val sendManager: E2eSendManager,
    private val groupSessions: E2eGroupSessionManager,
    private val applier: E2eMessageMutationApplier,
    private val blockedRepo: BlockedNumberRepository,
    // Chunked-transfer stamp heal (see [healedRow]). Nullable
    // with a null default so hand-constructed manager tests
    // keep compiling; Hilt always provides the real DAO.
    private val attachmentDao: AttachmentDao? = null,
    // Direct channel first when already connected
    // (Kristin, 2026-12-28): acked delivery spends no
    // SMS; no ack falls back to the encrypted SMS packet
    // exactly once. Lazy + nullable for hand-built tests.
    private val directExtras:
    dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
) {

    /**
     * Edits our own identified encrypted text [messageId] to
     * [newBody] everywhere. Editing to the current body is a
     * no-op success (no dispatch, no revision bump).
     */
    suspend fun editMessage(messageId: Long, newBody: String): Outcome<Unit> {
        if (newBody.isBlank()) {
            return Outcome.Failure(AppError.Validation("edited message must not be blank"))
        }
        val row = messageDao.findById(messageId)
            ?: return Outcome.Failure(AppError.NotFound("message"))
        if (newBody == row.body) return Outcome.Success(Unit)
        return mutate(row, isDelete = false, newBody = newBody)
    }

    /** Deletes our own identified encrypted text or media [messageId] for everyone. */
    suspend fun deleteForEveryone(messageId: Long): Outcome<Unit> {
        val row = messageDao.findById(messageId)
            ?: return Outcome.Failure(AppError.NotFound("message"))
        return mutate(healedRow(row), isDelete = true, newBody = null)
    }

    /**
     * A chunked-transfer row sent before its UUID was stamped
     * (the peer's media-delete declaration had not landed at
     * send time) heals here: the shared UUID derives from the
     * transfer id in the chunk wire name — the same derivation
     * the receiver stamps from the key message — so the row
     * stamps itself and the delete can name it. Anything else
     * returns unchanged.
     */
    private suspend fun healedRow(row: MessageEntity): MessageEntity {
        if (!row.e2eMessageId.isNullOrBlank()) return row
        val dao = attachmentDao ?: return row
        val chunkName = runCatching { dao.chunkNameForMessage(row.id) }
            .getOrNull()
        val derived = chunkedTransferMessageId(chunkName) ?: return row
        runCatching { messageDao.setE2eMessageId(row.id, derived) }
        return row.copy(e2eMessageId = derived)
    }

    /**
     * Deletes several of our own messages for everyone as one
     * removal (a grouped HD send's members): every member is
     * validated first, every delete mutation dispatches, and
     * only then do all local rows erase in ONE batch — the
     * sender's stack vanishes whole instead of shrinking member
     * by member. A member whose dispatch fails stays (and is
     * reported); the dispatched members still erase together.
     */
    suspend fun deleteManyForEveryone(messageIds: List<Long>): Outcome<Unit> {
        val rows = mutableListOf<MessageEntity>()
        for (messageId in messageIds.distinct()) {
            val found = messageDao.findById(messageId)
                ?: return Outcome.Failure(AppError.NotFound("message"))
            val row = healedRow(found)
            if (validate(row, isDelete = true) == null) {
                return Outcome.Failure(
                    AppError.Validation("this message cannot be edited or deleted for everyone"),
                )
            }
            rows += row
        }
        if (rows.isEmpty()) return Outcome.Success(Unit)
        val now = System.currentTimeMillis()
        val dispatched = mutableListOf<E2eMessageMutationApplier.OwnDelete>()
        var failure: Outcome.Failure? = null
        for (row in rows) {
            val e2eId = validate(row, isDelete = true) ?: continue
            val revision = row.editRevision + 1
            val members = row.address.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            val outcome = if (members.size > 1) {
                dispatchGroup(row, members, e2eId, revision, isDelete = true, null, now)
            } else {
                dispatchOneToOne(row, e2eId, revision, isDelete = true, null, now)
            }
            when (outcome) {
                is Outcome.Success -> dispatched += E2eMessageMutationApplier.OwnDelete(
                    messageId = row.id,
                    scopeKey = scopeKeyFor(members),
                    e2eMessageId = e2eId,
                    revision = revision,
                    deletedAt = now,
                )
                is Outcome.Failure -> if (failure == null) failure = outcome
            }
        }
        if (dispatched.isNotEmpty()) {
            val applied = applier.applyOwnDeletes(dispatched, now)
            if (!applied && failure == null) {
                failure = Outcome.Failure(
                    AppError.Telephony("the change was sent but could not be applied here"),
                )
            }
        }
        return failure ?: Outcome.Success(Unit)
    }

    private suspend fun mutate(
        row: MessageEntity,
        isDelete: Boolean,
        newBody: String?,
    ): Outcome<Unit> {
        val e2eId = validate(row, isDelete) ?: return Outcome.Failure(
            AppError.Validation("this message cannot be edited or deleted for everyone"),
        )
        val now = System.currentTimeMillis()
        val revision = row.editRevision + 1
        if (!isDelete &&
            newBody.orEmpty().length > E2eMessageMutationCodec.MAX_WIRE_CHARS
        ) {
            return Outcome.Failure(
                AppError.Validation("edited message is too long to send encrypted"),
            )
        }
        val members = row.address.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val dispatched = if (members.size > 1) {
            dispatchGroup(row, members, e2eId, revision, isDelete, newBody, now)
        } else {
            dispatchOneToOne(row, e2eId, revision, isDelete, newBody, now)
        }
        if (dispatched is Outcome.Failure) return dispatched
        val scopeKey = scopeKeyFor(members)
        val applied = if (isDelete) {
            applier.applyOwnDelete(row.id, scopeKey, e2eId, revision, now, now)
        } else {
            applier.applyOwnEdit(
                row.id,
                scopeKey,
                e2eId,
                revision,
                now,
                newBody.orEmpty(),
                now,
            )
        }
        return if (applied) {
            Outcome.Success(Unit)
        } else {
            // Dispatched everywhere but the local row would not
            // take it (it changed under us, or its erase failed):
            // say so instead of claiming a completeness that did
            // not happen.
            Outcome.Failure(
                AppError.Telephony("the change was sent but could not be applied here"),
            )
        }
    }

    /**
     * The stable UUID when [row] may be mutated, else null: ours,
     * encrypted, identified, visible, SENT or DELIVERED, and the
     * right shape — a text with no attachments for an edit, a
     * text or an identified media row for a delete.
     */
    private fun validate(row: MessageEntity, isDelete: Boolean): String? {
        val e2eId = row.e2eMessageId
            ?.takeIf { E2eMessageMutationCodec.isValidMessageId(it) }
            ?: return null
        val shapeOk = if (isDelete) {
            (row.type == MessageType.SMS && row.attachmentsCount == 0) ||
                (row.type == MessageType.MMS && row.attachmentsCount > 0)
        } else {
            row.type == MessageType.SMS && row.attachmentsCount == 0
        }
        val qualifies = row.direction == MessageDirection.OUTGOING &&
            row.encrypted &&
            !row.decryptFailed &&
            !row.hidden &&
            shapeOk &&
            (row.status == MessageStatus.SENT || row.status == MessageStatus.DELIVERED)
        return if (qualifies) e2eId else null
    }

    /** Whether [row] is identified media (delete needs bit 5, not bit 4). */
    private fun isMedia(row: MessageEntity): Boolean =
        row.type == MessageType.MMS && row.attachmentsCount > 0

    @Suppress("LongParameterList")
    private suspend fun dispatchOneToOne(
        row: MessageEntity,
        e2eId: String,
        revision: Int,
        isDelete: Boolean,
        newBody: String?,
        now: Long,
    ): Outcome<Unit> {
        if (runCatching { blockedRepo.isBlocked(row.address) }.getOrDefault(false)) {
            return Outcome.Failure(AppError.RecipientBlocked)
        }
        // Re-check the session + capability at mutation time:
        // ENCRYPTED and bit 4 for texts, bit 5 for media. A peer
        // that no longer declares the bit refuses — the delete
        // must never claim a removal it cannot cause.
        val decision = sendManager.decideSend(row.address, newBody.orEmpty())
        val capable = decision is E2eSendGate.Decision.Encrypted &&
            if (isMedia(row)) decision.mediaDeleteCapable else decision.editDeleteCapable
        if (!capable) {
            return Outcome.Failure(
                AppError.Validation("this contact cannot receive edits or deletions"),
            )
        }
        // Compact binary mutation (flags2 bit 3): 25 bytes of
        // overhead instead of the JSON envelope's ~78, so a
        // delete and a short edit fit one SMS segment.
        val compactBinary = (decision as E2eSendGate.Decision.Encrypted)
            .compactBinaryCapable
        val payload = mutationPayload(e2eId, revision, isDelete, newBody, now, compactBinary)
        // Direct first when the channel is already up:
        // the peer acks applying it, and only then is
        // the mutation claimed dispatched (stronger than
        // today's SMS-dispatch claim). No ack inside the
        // bounded wait — old direct build, dying channel
        // — falls back to the encrypted SMS packet below
        // exactly once; the receiver's same-revision
        // replay makes a late direct apply plus this SMS
        // idempotent. Groups keep the SMS path.
        val directAcked = runCatching {
            directExtras?.get()?.sendMutationDirect(
                row.address,
                isDelete,
                payload,
            ) == true
        }.getOrDefault(false)
        if (directAcked) return Outcome.Success(Unit)
        return sendManager.sendMessageMutationBytes(
            address = row.address,
            mutationJson = payload,
            date = now,
            subId = row.subId,
            payloadType = if (isDelete) {
                E2ePayloadType.MESSAGE_DELETE
            } else {
                E2ePayloadType.MESSAGE_EDIT
            },
        )
    }

    /** One mutation envelope: binary for a compact peer, legacy JSON otherwise. */
    private fun mutationPayload(
        e2eId: String,
        revision: Int,
        isDelete: Boolean,
        newBody: String?,
        now: Long,
        compactBinary: Boolean,
    ): ByteArray = when {
        compactBinary && isDelete ->
            E2eMessageMutationCodec.encodeDeleteBinary(e2eId, revision, now)
        compactBinary ->
            E2eMessageMutationCodec.encodeEditBinary(
                e2eId,
                revision,
                now,
                newBody.orEmpty(),
            )
        isDelete -> E2eMessageMutationCodec.encodeDelete(e2eId, revision, now)
            .toByteArray(Charsets.UTF_8)
        else -> E2eMessageMutationCodec.encodeEdit(e2eId, revision, now, newBody.orEmpty())
            .toByteArray(Charsets.UTF_8)
    }

    @Suppress("LongParameterList")
    private suspend fun dispatchGroup(
        row: MessageEntity,
        members: List<String>,
        e2eId: String,
        revision: Int,
        isDelete: Boolean,
        newBody: String?,
        now: Long,
    ): Outcome<Unit> {
        if (members.any { runCatching { blockedRepo.isBlocked(it) }.getOrDefault(false) }) {
            return Outcome.Failure(AppError.RecipientBlocked)
        }
        // Every member must still be ENCRYPTED + capable (bit 4
        // texts, bit 5 media): one member without the bit
        // refuses the whole mutation.
        val decision = groupSessions.decideGroupSend(members, newBody.orEmpty())
        val capable = decision is E2eGroupSendGate.Decision.Encrypted &&
            if (isMedia(row)) decision.mediaDeleteCapable else decision.editDeleteCapable
        if (!capable) {
            return Outcome.Failure(
                AppError.Validation("this group cannot receive edits or deletions"),
            )
        }
        // Compact binary only when EVERY member declared it —
        // the one fragment set goes to all of them.
        val compactBinary = (decision as E2eGroupSendGate.Decision.Encrypted)
            .compactBinaryCapable
        val payload = mutationPayload(e2eId, revision, isDelete, newBody, now, compactBinary)
        val encrypted = groupSessions.encryptGroupMessageBytes(
            memberAddresses = members,
            body = payload,
            subId = row.subId,
            date = now,
            payloadType = if (isDelete) {
                E2ePayloadType.GROUP_MESSAGE_DELETE
            } else {
                E2ePayloadType.GROUP_MESSAGE_EDIT
            },
        )
        val fragments = when (encrypted) {
            is Outcome.Success -> encrypted.value.fragments
            is Outcome.Failure -> return Outcome.Failure(encrypted.error)
        }
        // One fragment set, fanned out to every member. Every
        // member is attempted even after a failure, so as many
        // as possible converge; any failure is reported and the
        // local row stays untouched (see the class KDoc).
        var failures = 0
        for (member in members) {
            // Partial direct: a connected member acks the
            // mutation fragment set over their channel, zero
            // SMS; anyone else gets the SMS set exactly once.
            val directAcked = runCatching {
                directExtras?.get()?.sendGroupFragmentsDirect(member, fragments) == true
            }.getOrDefault(false)
            if (directAcked) continue
            val sent = sendManager.sendGroupMessageMutation(
                address = member,
                fragments = fragments,
                date = now,
                subId = row.subId,
            )
            if (sent is Outcome.Failure) failures++
        }
        return if (failures == 0) {
            Outcome.Success(Unit)
        } else {
            Timber.w("E2E: group mutation dispatch failed for %d member(s)", failures)
            Outcome.Failure(
                AppError.Telephony(
                    "the change could not be sent to $failures group member(s)",
                ),
            )
        }
    }

    /**
     * The pending-table scope for our own mutation: the 1:1 peer,
     * or the group id derived from the full member list. When our
     * own number is unknown the group id cannot be formed — the
     * dispatch above would already have failed in that case, so
     * the member list itself is a safe fallback key for the
     * tombstone record.
     */
    private suspend fun scopeKeyFor(members: List<String>): String {
        if (members.size <= 1) {
            return E2eMessageMutationApplier.scopeOneToOne(members.firstOrNull().orEmpty())
        }
        val own = groupSessions.ownNumber()
        return if (own != null) {
            val full = E2eGroupWireFormat.canonicalMembers(members + own)
            E2eMessageMutationApplier.scopeGroup(E2eGroupWireFormat.deriveGroupIdHex(full))
        } else {
            "group-members:${members.sorted().joinToString(";")}"
        }
    }
}
