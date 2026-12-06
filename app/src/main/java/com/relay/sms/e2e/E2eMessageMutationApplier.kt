/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.E2eMessageMutationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2eMessageMutationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.repository.ConversationEraser
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.sync.MessageMutationSyncForwarder
import com.relay.sms.sync.SyncProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Edit/delete — applies authenticated edit/delete mutations to
 * the local store, and remembers the ones whose original has not
 * arrived yet (or must never come back).
 *
 * Authentication happens BEFORE this class is called: a 1:1
 * mutation decrypted under the peer's pairwise session, a group
 * mutation under the sender's sender key. This class then checks
 * the target itself — the row must carry the mutation's UUID, sit
 * in the mutation's conversation, and be an incoming encrypted
 * message from the mutation's sender. An edit additionally
 * requires a text with no attachments; a delete may name media
 * (every chunk row sharing the UUID goes together). A row
 * matching only the UUID (another conversation, our own row,
 * another sender) is never touched.
 *
 * Ordering, per identified message:
 *
 * - Only a strictly higher revision than both the stored
 *   mutation and the row applies. A replay (same revision) is
 *   idempotent, a stale mutation (lower revision) is ignored —
 *   fragment sets reorder and repeat freely over SMS, and the
 *   sender's revision is the only order that means anything.
 *   There is no edit window: an old message edits like a new one.
 * - A delete is terminal. Once a delete tombstone is stored, no
 *   edit replaces it, however high its revision: in the sender's
 *   own sequence nothing legitimate follows a delete, and the
 *   tombstone is what stops a replayed original (or a stale
 *   edit) from resurrecting the message.
 * - A mutation that arrives before its original is stored as
 *   pending ([Result.PENDING]) and applied by
 *   [onOriginalInserted] the moment the original lands — before
 *   the caller notifies, so a message deleted before it arrived
 *   never notifies and an edited one notifies with its edited
 *   body.
 *
 * Applying an edit rewrites body / edited marker / revision only:
 * reactions, read and starred state survive; reply quote
 * snapshots pointing at the row are refreshed; the conversation
 * preview is recomputed (search follows the body through the FTS
 * content triggers); and any posted notification for the row is
 * cancelled rather than left showing the old text — an edit is
 * not a new message, so no new notification replaces it.
 *
 * Applying a delete goes through [ConversationEraser.eraseMessage]
 * — the existing eraser path, so the system copy, attachment
 * files and the notification go with the row — then clears a
 * pinned reference and recomputes the unread count and preview.
 *
 * All entry points serialize on one mutex: two mutations (or a
 * mutation and its original) racing on different receiver threads
 * must still observe one order.
 */
@Singleton
class E2eMessageMutationApplier @Inject constructor(
    private val messageDao: MessageDao,
    private val mutationDao: E2eMessageMutationDao,
    private val conversationDao: ConversationDao,
    private val eraser: ConversationEraser,
    private val notifications: ConversationNotificationCanceller,
    // Lazy: the forwarder reaches the sync server, which reaches
    // back through its message source — deferring it keeps the
    // Hilt graph acyclic, like the forwarder's own server Lazy.
    private val syncForwarder: dagger.Lazy<MessageMutationSyncForwarder>,
    // Media delete cleanup (chunk cache, retained source, key
    // rows). Nullable with defaults so hand-built tests keep
    // compiling; Hilt always provides the real ones.
    private val attachmentDao: AttachmentDao? = null,
    private val mediaKeys: E2eMediaKeyStore? = null,
    private val retainedChunks: E2eChunkRetainedStore? = null,
    @ApplicationContext private val context: Context? = null,
) {
    private val mutex = Mutex()

    /** What one received mutation did. */
    enum class Result {
        /** Applied to the original row now. */
        APPLIED,

        /** Stored: the original is not here (yet), or its erase must be retried. */
        PENDING,

        /** Replay, stale revision, or terminal-delete conflict: nothing changed. */
        IGNORED,
    }

    /**
     * What [onOriginalInserted] left of the original: [deleted]
     * when a pending delete removed it before anyone saw it, and
     * the [body] to notify with otherwise (the edited body when a
     * pending edit applied).
     */
    data class OriginalOutcome(val deleted: Boolean, val body: String?)

    /**
     * Applies one authenticated received [mutation] in [scopeKey]
     * from [senderAddress]. [conversationId] is the resolved
     * conversation the mutation belongs to, or null when it does
     * not exist yet (a 1:1 mutation before any thread) — the
     * mutation then only stores as pending. [now] stamps the
     * stored row.
     */
    suspend fun applyReceived(
        scopeKey: String,
        senderAddress: String,
        mutation: E2eMessageMutationCodec.Mutation,
        isDelete: Boolean,
        conversationId: Long?,
        now: Long,
    ): Result = mutex.withLock {
        val sender = senderAddress.canonicalPhone()
        val stored = mutationDao.find(scopeKey, sender, mutation.id)
        val storedWins = stored != null && (
            stored.kind == E2eMessageMutationEntity.KIND_DELETE ||
                mutation.rev <= stored.revision
            )
        if (storedWins) {
            // Terminal delete, replay, or stale revision: the
            // stored mutation already says everything this one
            // could. First writer wins a same-revision conflict.
            return@withLock Result.IGNORED
        }
        val targets = conversationId?.let { findTargets(mutation.id, it, sender, isDelete) }
            .orEmpty()
        val target = targets.firstOrNull()
        if (target != null && mutation.rev <= target.editRevision) {
            // Stale against the row itself (an edit already
            // applied past this mutation): do not even store it —
            // a stored stale delete would wrongly block the
            // sender's later, legitimate edits.
            return@withLock Result.IGNORED
        }
        mutationDao.upsert(
            E2eMessageMutationEntity(
                scopeKey = scopeKey,
                senderAddress = sender,
                e2eMessageId = mutation.id,
                kind = if (isDelete) {
                    E2eMessageMutationEntity.KIND_DELETE
                } else {
                    E2eMessageMutationEntity.KIND_EDIT
                },
                revision = mutation.rev,
                mutatedAt = mutation.at,
                body = mutation.body,
                updatedAt = now,
            ),
        )
        if (target == null) {
            Timber.i("E2E: edit/delete mutation stored pending its original")
            return@withLock Result.PENDING
        }
        var applied = true
        for (row in targets) {
            val rowApplied = applyToTarget(row, mutation, isDelete)
            if (rowApplied) forwardReceived(row, mutation, isDelete)
            applied = applied && rowApplied
        }
        if (applied) Result.APPLIED else Result.PENDING
    }

    /**
     * The original row [messageId] just landed in [scopeKey] from
     * [senderAddress]: applies any pending mutation stored for it
     * before the caller notifies. A row with no stored mutation
     * (the ordinary case) returns its own body untouched.
     */
    suspend fun onOriginalInserted(
        messageId: Long,
        scopeKey: String,
        senderAddress: String,
    ): OriginalOutcome = mutex.withLock {
        val row = messageDao.findById(messageId)
            ?: return@withLock OriginalOutcome(deleted = false, body = null)
        val e2eId = row.e2eMessageId
            ?: return@withLock OriginalOutcome(deleted = false, body = row.body)
        val sender = senderAddress.canonicalPhone()
        val stored = mutationDao.find(scopeKey, sender, e2eId)
            ?: return@withLock OriginalOutcome(deleted = false, body = row.body)
        val isDelete = stored.kind == E2eMessageMutationEntity.KIND_DELETE
        if (!isMutationTarget(row, row.conversationId, sender, isDelete) ||
            stored.revision <= row.editRevision
        ) {
            return@withLock OriginalOutcome(deleted = false, body = row.body)
        }
        val mutation = E2eMessageMutationCodec.Mutation(
            id = e2eId,
            rev = stored.revision,
            at = stored.mutatedAt,
            body = stored.body,
        )
        var applied = true
        val rows = if (isDelete) {
            findTargets(e2eId, row.conversationId, sender, isDelete = true)
                .ifEmpty { listOf(row) }
        } else {
            listOf(row)
        }
        for (targetRow in rows) {
            val rowApplied = applyToTarget(targetRow, mutation, isDelete)
            if (rowApplied) forwardReceived(targetRow, mutation, isDelete)
            applied = applied && rowApplied
        }
        when {
            isDelete && applied -> OriginalOutcome(deleted = true, body = null)
            isDelete -> OriginalOutcome(deleted = false, body = row.body)
            applied -> OriginalOutcome(deleted = false, body = stored.body ?: row.body)
            else -> OriginalOutcome(deleted = false, body = row.body)
        }
    }

    /**
     * Applies our own edit locally after its dispatch was
     * accepted everywhere it had to go (see
     * [E2eMessageMutationManager]): records the mutation and
     * rewrites the row. False when the row no longer accepts the
     * revision (it changed under us).
     */
    suspend fun applyOwnEdit(
        messageId: Long,
        scopeKey: String,
        e2eMessageId: String,
        revision: Int,
        editedAt: Long,
        body: String,
        now: Long,
    ): Boolean = mutex.withLock {
        val row = messageDao.findById(messageId) ?: return@withLock false
        mutationDao.upsert(
            ownMutation(scopeKey, e2eMessageId, isDelete = false, revision, editedAt, body, now),
        )
        applyEditToRow(row, body, editedAt, revision)
    }

    /**
     * Applies our own delete locally after its dispatch was
     * accepted: records the tombstone, then erases the row
     * through the existing eraser path. False when the erase did
     * not complete (the tombstone stays, so the delete is not
     * forgotten).
     */
    suspend fun applyOwnDelete(
        messageId: Long,
        scopeKey: String,
        e2eMessageId: String,
        revision: Int,
        deletedAt: Long,
        now: Long,
    ): Boolean = mutex.withLock {
        val row = messageDao.findById(messageId) ?: return@withLock false
        mutationDao.upsert(
            ownMutation(scopeKey, e2eMessageId, isDelete = true, revision, deletedAt, null, now),
        )
        // Media delete: every own row sharing the UUID in this
        // conversation goes together (chunk rows of one
        // transfer). The named row always goes.
        val rows = messageDao.findByE2eMessageId(e2eMessageId).filter {
            it.conversationId == row.conversationId &&
                it.direction == MessageDirection.OUTGOING && it.encrypted
        }.ifEmpty { listOf(row) }
        var erased = true
        for (targetRow in rows) erased = eraseRow(targetRow) && erased
        erased
    }

    /**
     * Media delete — a media row just gained its stable UUID
     * (key and part met, in either order): applies a pending
     * delete stored for that UUID from the row's sender, before
     * the caller notifies. True when the row was deleted.
     * Scope-agnostic on purpose: the stamp path does not know
     * the group id, so the stored mutation is matched by UUID +
     * authenticated sender + this row's conversation instead —
     * the same checks [applyReceived] runs.
     */
    suspend fun applyPendingDeleteForRow(messageId: Long): Boolean = mutex.withLock {
        val row = messageDao.findById(messageId) ?: return@withLock false
        val e2eId = row.e2eMessageId ?: return@withLock false
        val sender = row.address.canonicalPhone()
        val stored = mutationDao.findByE2eMessageId(e2eId).firstOrNull {
            it.kind == E2eMessageMutationEntity.KIND_DELETE &&
                it.senderAddress.canonicalPhone() == sender
        } ?: return@withLock false
        if (!isMutationTarget(row, row.conversationId, sender, isDelete = true)) {
            return@withLock false
        }
        val mutation = E2eMessageMutationCodec.Mutation(
            id = e2eId,
            rev = stored.revision,
            at = stored.mutatedAt,
            body = null,
        )
        var applied = true
        for (targetRow in findTargets(e2eId, row.conversationId, sender, isDelete = true)) {
            val rowApplied = applyToTarget(targetRow, mutation, isDelete = true)
            if (rowApplied) forwardReceived(targetRow, mutation, isDelete = true)
            applied = applied && rowApplied
        }
        applied
    }

    /**
     * Peer-origin mutations also reach linked devices: an edit
     * broadcasts `message_updated`, a delete broadcasts
     * `message_deleted` AND records the hub sync tombstone, so a
     * device offline during the peer delete still removes its
     * stale copy on reconnect. Best-effort inside the forwarder.
     */
    private suspend fun forwardReceived(
        target: MessageEntity,
        mutation: E2eMessageMutationCodec.Mutation,
        isDelete: Boolean,
    ) {
        val forwarder = runCatching { syncForwarder.get() }.getOrNull() ?: return
        if (isDelete) {
            forwarder.onMessageDeleted(target.id, target.conversationId)
        } else {
            forwarder.onMessageEdited(
                SyncProtocol.MessageUpdated(
                    messageId = target.id.toString(),
                    conversationId = target.conversationId.toString(),
                    body = mutation.body,
                    editedAt = mutation.at,
                    editRevision = mutation.rev,
                    e2eMessageId = mutation.id,
                ),
            )
        }
    }

    private fun ownMutation(
        scopeKey: String,
        e2eMessageId: String,
        isDelete: Boolean,
        revision: Int,
        mutatedAt: Long,
        body: String?,
        now: Long,
    ): E2eMessageMutationEntity = E2eMessageMutationEntity(
        scopeKey = scopeKey,
        senderAddress = E2eMessageMutationEntity.SENDER_SELF,
        e2eMessageId = e2eMessageId,
        kind = if (isDelete) {
            E2eMessageMutationEntity.KIND_DELETE
        } else {
            E2eMessageMutationEntity.KIND_EDIT
        },
        revision = revision,
        mutatedAt = mutatedAt,
        body = body,
        updatedAt = now,
    )

    /**
     * Every row a mutation may touch: one for a text, every
     * chunk row sharing the UUID for a media delete.
     */
    private suspend fun findTargets(
        e2eMessageId: String,
        conversationId: Long,
        senderCanonical: String,
        isDelete: Boolean,
    ): List<MessageEntity> = messageDao.findByE2eMessageId(e2eMessageId)
        .filter { isMutationTarget(it, conversationId, senderCanonical, isDelete) }

    /**
     * Whether [row] is the original a mutation from
     * [senderCanonical] in [conversationId] may touch: same
     * conversation, incoming, encrypted, visible, sent by that
     * sender. An edit requires a text with no attachments
     * (media is never edited); a delete may name an identified
     * media row (MMS with attachments) as well as a text.
     */
    private fun isMutationTarget(
        row: MessageEntity,
        conversationId: Long,
        senderCanonical: String,
        isDelete: Boolean,
    ): Boolean {
        val shapeOk = if (isDelete) {
            (row.type == MessageType.SMS && row.attachmentsCount == 0) ||
                (row.type == MessageType.MMS && row.attachmentsCount > 0)
        } else {
            row.type == MessageType.SMS && row.attachmentsCount == 0
        }
        return row.conversationId == conversationId &&
            row.direction == MessageDirection.INCOMING &&
            row.encrypted &&
            !row.decryptFailed &&
            !row.hidden &&
            shapeOk &&
            row.address.canonicalPhone() == senderCanonical
    }

    /** Applies a validated mutation to its target row. False only when an erase failed. */
    private suspend fun applyToTarget(
        target: MessageEntity,
        mutation: E2eMessageMutationCodec.Mutation,
        isDelete: Boolean,
    ): Boolean = if (isDelete) {
        eraseRow(target)
    } else {
        applyEditToRow(target, mutation.body.orEmpty(), mutation.at, mutation.rev)
    }

    private suspend fun applyEditToRow(
        row: MessageEntity,
        body: String,
        editedAt: Long,
        revision: Int,
    ): Boolean {
        val changed = messageDao.applyE2eEdit(row.id, body, editedAt, revision)
        if (changed == 0) return false
        // Replies quoting this row show the edited excerpt, the
        // list preview follows the new body, and a posted
        // notification never keeps showing the old text.
        messageDao.updateReplyQuoteTextForTarget(
            row.conversationId,
            row.id,
            ReplyQuote(row.address, body).excerpt,
        )
        messageDao.refreshConversationPreview(row.conversationId)
        notifications.cancelForMessage(row.conversationId, row.id)
        return true
    }

    private suspend fun eraseRow(row: MessageEntity): Boolean {
        // Media delete cleanup, read BEFORE the erase cascades
        // the attachment rows away: Relay-owned chunk caches,
        // the retained source (own sends), and the media key
        // rows. Best-effort — the row erase is the contract.
        val mediaCleanup = runCatching { mediaCleanupFor(row.id) }.getOrNull()
        val erased = eraser.eraseMessage(row.id)
        if (!erased) {
            Timber.w("E2E: edit/delete erase did not complete for message %d", row.id)
            return false
        }
        conversationDao.clearPinnedMessageIfMessage(row.id)
        conversationDao.recomputeUnreadCount(row.conversationId)
        messageDao.refreshConversationPreview(row.conversationId)
        mediaCleanup?.let { runCatching { it() } }
        return true
    }

    /**
     * The Relay-owned copies a media delete must also remove,
     * as a deferred action (run after the row erase succeeds):
     * chunk reassembly/preview caches, the retained chunk
     * source, and the per-file key rows — so a deleted transfer
     * cannot be re-served to a key/chunk request afterwards.
     * Copies outside Relay (exports, screenshots, other apps)
     * are not ours to erase; delete-for-everyone is cooperative.
     */
    private suspend fun mediaCleanupFor(messageId: Long): (suspend () -> Unit)? {
        val dao = attachmentDao ?: return null
        val attachments = dao.findForMessage(messageId)
        if (attachments.isEmpty()) return null
        val transferIds = mutableSetOf<String>()
        val fileIds = mutableListOf<String>()
        for (attachment in attachments) {
            parseChunkTransfer(attachment.fileName)?.let { transferIds += it.transferId }
            val fileId = RelayMediaFilename.parse(attachment.fileName) ?: continue
            fileIds += fileId
            val keyName = mediaKeys?.get(fileId)?.fileName
            parseChunkTransfer(keyName)?.let { transferIds += it.transferId }
        }
        if (transferIds.isEmpty() && fileIds.isEmpty()) return null
        return {
            for (transferId in transferIds) {
                retainedChunks?.delete(transferId)
                val dir = context?.let { File(it.cacheDir, "chunked_media") }
                dir?.listFiles()
                    ?.filter { it.name.startsWith("$transferId.") }
                    ?.forEach { runCatching { it.delete() } }
            }
            for (fileId in fileIds) mediaKeys?.delete(fileId)
        }
    }

    companion object {
        /** The pending-table scope of a 1:1 thread with [address]. */
        fun scopeOneToOne(address: String): String = "1:1:${address.canonicalPhone()}"

        /** The pending-table scope of the encrypted group [groupIdHex]. */
        fun scopeGroup(groupIdHex: String): String = "group:${groupIdHex.lowercase()}"
    }
}
