/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony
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
 * Applying a delete goes through [ConversationEraser.eraseMessages]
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
        val applied = applyToTargets(targets, mutation, isDelete)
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
        if (stored.revision <= row.editRevision ||
            (!isDelete && !isMutationTarget(row, row.conversationId, sender, isDelete = false))
        ) {
            return@withLock OriginalOutcome(deleted = false, body = row.body)
        }
        val mutation = E2eMessageMutationCodec.Mutation(
            id = e2eId,
            rev = stored.revision,
            at = stored.mutatedAt,
            body = stored.body,
        )
        val rows = if (isDelete) {
            findTargets(e2eId, row.conversationId, sender, isDelete = true)
                .ifEmpty { listOf(row) }
        } else {
            listOf(row)
        }
        val applied = applyToTargets(rows, mutation, isDelete)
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
    ): Boolean = applyOwnDeletes(
        listOf(OwnDelete(messageId, scopeKey, e2eMessageId, revision, deletedAt)),
        now,
    )

    /** One own delete to apply locally (see [applyOwnDeletes]). */
    data class OwnDelete(
        val messageId: Long,
        val scopeKey: String,
        val e2eMessageId: String,
        val revision: Int,
        val deletedAt: Long,
    )

    /**
     * Applies our own deletes locally after their dispatches
     * were accepted: records every tombstone, then erases every
     * row of every named transfer/member in ONE batch, so a
     * grouped send vanishes whole instead of shrinking member
     * by member (and each HD transfer never shows its grey
     * loader running backwards). False when a named row is gone
     * or the batch erase did not complete (the tombstones stay,
     * so the deletes are not forgotten).
     */
    suspend fun applyOwnDeletes(deletes: List<OwnDelete>, now: Long): Boolean =
        mutex.withLock {
            if (deletes.isEmpty()) return@withLock true
            val rows = mutableListOf<MessageEntity>()
            var complete = true
            for (delete in deletes) {
                val row = messageDao.findById(delete.messageId)
                if (row == null) {
                    complete = false
                    continue
                }
                mutationDao.upsert(
                    ownMutation(
                        delete.scopeKey,
                        delete.e2eMessageId,
                        isDelete = true,
                        delete.revision,
                        delete.deletedAt,
                        null,
                        now,
                    ),
                )
                // Media delete: every own row sharing the UUID in
                // this conversation goes together (chunk rows of
                // one transfer), plus unstamped sibling chunks of
                // the same transfer. The named row always goes.
                rows += ownDeleteRows(row, delete.e2eMessageId)
            }
            val erased = eraseRows(rows.distinctBy { it.id })
            if (erased) {
                forwardDeleted(rows.distinctBy { it.id })
            }
            complete && erased
        }

    /** Every own row one own delete takes: UUID rows + transfer siblings. */
    private suspend fun ownDeleteRows(
        row: MessageEntity,
        e2eMessageId: String,
    ): List<MessageEntity> {
        val stamped = messageDao.findByE2eMessageId(e2eMessageId).filter {
            it.conversationId == row.conversationId &&
                it.direction == MessageDirection.OUTGOING && it.encrypted
        }.ifEmpty { listOf(row) }
        val siblings = transferSiblings(stamped, row.conversationId) {
            it.direction == MessageDirection.OUTGOING && it.encrypted
        }
        return (stamped + siblings).distinctBy { it.id }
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
        val mutation = E2eMessageMutationCodec.Mutation(
            id = e2eId,
            rev = stored.revision,
            at = stored.mutatedAt,
            body = null,
        )
        val targets = findTargets(e2eId, row.conversationId, sender, isDelete = true)
        if (targets.isEmpty()) return@withLock false
        applyToTargets(targets, mutation, isDelete = true)
    }

    /**
     * Peer-origin mutations also reach linked devices: an edit
     * broadcasts `message_updated`, a delete broadcasts
     * `message_deleted` AND records the hub sync tombstone, so a
     * device offline during the peer delete still removes its
     * stale copy on reconnect. Best-effort inside the forwarder.
     */
    private suspend fun forwardReceived(
        targets: List<MessageEntity>,
        mutation: E2eMessageMutationCodec.Mutation,
        isDelete: Boolean,
    ) {
        if (isDelete) {
            forwardDeleted(targets)
            return
        }
        val forwarder = runCatching { syncForwarder.get() }.getOrNull() ?: return
        for (target in targets) {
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

    /** One batch forward for a whole deleted transfer/group. */
    private suspend fun forwardDeleted(targets: List<MessageEntity>) {
        val forwarder = runCatching { syncForwarder.get() }.getOrNull() ?: return
        forwarder.onMessagesDeleted(targets.map { it.id to it.conversationId })
    }

    /**
     * Applies a validated mutation to its target rows: an edit
     * rewrites its one row; a delete erases EVERY row (all
     * chunks, all grouped members already collected) in one
     * batch transaction and forwards one batch frame — the
     * thread and linked devices see the media present, then
     * gone, with no half-deleted state between.
     */
    private suspend fun applyToTargets(
        targets: List<MessageEntity>,
        mutation: E2eMessageMutationCodec.Mutation,
        isDelete: Boolean,
    ): Boolean {
        if (!isDelete) {
            var applied = true
            for (target in targets) {
                val rowApplied = applyEditToRow(target, mutation.body.orEmpty(), mutation.at, mutation.rev)
                if (rowApplied) forwardReceived(listOf(target), mutation, isDelete = false)
                applied = applied && rowApplied
            }
            return applied
        }
        val erased = eraseRows(targets)
        if (erased) forwardReceived(targets, mutation, isDelete = true)
        return erased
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
     * Every row a mutation may touch: one for a text edit; for
     * a delete, every chunk row of the named media — stamped
     * UUID rows, rows resolved through the media keys naming
     * the UUID (their stamp never landed), and unstamped
     * sibling chunks of the same transfer(s). A delete target
     * need not be visible or decryptable: a decrypt-failed or
     * hidden chunk row authenticated by UUID/transfer + sender
     * + conversation is exactly the leftover that used to
     * survive as "this message couldn't be decrypted" after a
     * grouped delete (Kristin 2026-12-07), so it goes with its
     * transfer. Edits keep the strict visible-text rule.
     */
    private suspend fun findTargets(
        e2eMessageId: String,
        conversationId: Long,
        senderCanonical: String,
        isDelete: Boolean,
    ): List<MessageEntity> {
        if (!isDelete) {
            return messageDao.findByE2eMessageId(e2eMessageId)
                .filter { isMutationTarget(it, conversationId, senderCanonical, isDelete = false) }
        }
        fun authenticated(row: MessageEntity): Boolean =
            row.conversationId == conversationId &&
                row.direction == MessageDirection.INCOMING &&
                row.encrypted &&
                row.address.canonicalPhone() == senderCanonical
        val stamped = messageDao.findByE2eMessageId(e2eMessageId).filter(::authenticated)
        // Rows whose UUID stamp never landed, found through the
        // media keys that name this UUID.
        val keyRows = mutableListOf<MessageEntity>()
        val dao = attachmentDao
        if (dao != null) {
            val keys = runCatching { mediaKeys?.keysForMessageId(e2eMessageId) }
                .getOrNull().orEmpty()
            for (key in keys) {
                val attachment = dao.findByFileName(RelayMediaFilename.fileNameFor(key.id))
                val row = attachment?.let { messageDao.findById(it.messageId) }
                if (row != null && authenticated(row)) keyRows += row
            }
        }
        val identified = (stamped + keyRows).distinctBy { it.id }
        val siblings = transferSiblings(identified, conversationId, ::authenticated)
        return (identified + siblings).distinctBy { it.id }
    }

    /**
     * Unstamped sibling chunk rows of the transfer(s) [rows]
     * belong to, in [conversationId], passing [authenticated].
     * Transfer identity resolves from the attachment name
     * directly or through its media key's original chunk name.
     */
    private suspend fun transferSiblings(
        rows: List<MessageEntity>,
        conversationId: Long,
        authenticated: (MessageEntity) -> Boolean,
    ): List<MessageEntity> {
        val dao = attachmentDao ?: return emptyList()
        if (rows.isEmpty()) return emptyList()
        val transferIds = mutableSetOf<String>()
        for (row in rows) {
            for (attachment in dao.findForMessage(row.id)) {
                transferIdOf(attachment.fileName)?.let { transferIds += it }
            }
        }
        if (transferIds.isEmpty()) return emptyList()
        val known = rows.mapTo(HashSet()) { it.id }
        val siblings = mutableListOf<MessageEntity>()
        for (attachment in dao.findForConversation(conversationId)) {
            val candidate = attachment.messageId !in known &&
                transferIdOf(attachment.fileName) in transferIds
            val row = if (candidate) messageDao.findById(attachment.messageId) else null
            if (row != null && authenticated(row)) siblings += row
        }
        return siblings.distinctBy { it.id }
    }

    /** The chunk transfer id an attachment belongs to, via name or media key. */
    private suspend fun transferIdOf(fileName: String?): String? {
        parseChunkTransfer(fileName)?.let { return it.transferId }
        val fileId = RelayMediaFilename.parse(fileName) ?: return null
        val keyName = runCatching { mediaKeys?.get(fileId)?.fileName }.getOrNull()
        return parseChunkTransfer(keyName)?.transferId
    }

    /**
     * Whether [row] is the original an EDIT from
     * [senderCanonical] in [conversationId] may touch: same
     * conversation, incoming, encrypted, visible, sent by that
     * sender, a text with no attachments (media is never
     * edited). Deletes authenticate in [findTargets] instead —
     * they must also take decrypt-failed/hidden chunk rows.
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

    private suspend fun applyEditToRow(
        row: MessageEntity,
        body: String,
        editedAt: Long,
        revision: Int,
    ): Boolean {
        val changed = messageDao.applyE2eEdit(row.id, body, editedAt, revision)
        if (changed == 0) return false
        // Plaintext system storage: the readable provider
        // copy follows the edit. A fragment row (storage
        // off) is left encoded, exactly as it was.
        updateProviderCopy(row, body)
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

    private suspend fun updateProviderCopy(row: MessageEntity, body: String) {
        val uri = row.telephonyUri?.takeIf { it.isNotBlank() } ?: return
        val resolver = context?.contentResolver ?: return
        // Vault suppression: a readable copy must not exist
        // (or be refreshed) for a Vault conversation. A
        // stray one the move-in scrub missed is deleted
        // here instead of edited.
        val inVault = runCatching {
            conversationDao.findById(row.conversationId)?.inVault
        }.getOrNull() != false
        runCatching {
            val current = resolver.query(
                Uri.parse(uri),
                arrayOf(Telephony.Sms.BODY),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            if (current != null && !current.startsWith("RLY1:")) {
                if (inVault) {
                    if (resolver.delete(Uri.parse(uri), null, null) > 0) {
                        messageDao.setTelephonyUri(row.id, null)
                    }
                } else {
                    resolver.update(
                        Uri.parse(uri),
                        ContentValues().apply {
                            put(Telephony.Sms.BODY, body)
                        },
                        null,
                        null,
                    )
                }
            }
        }.onFailure { Timber.w(it, "E2E: provider copy edit failed") }
    }

    /**
     * Erases [rows] as ONE visible removal: media cleanup is
     * collected for the whole set first, every row deletes in
     * one transaction ([ConversationEraser.eraseMessages]), and
     * pin/unread/preview reconcile once per conversation. Keys
     * and caches go only after every row is gone, so no
     * remaining chunk can reclassify as incomplete or
     * contentless mid-delete. False when the batch aborted
     * (nothing was erased; the caller keeps the delete pending).
     */
    private suspend fun eraseRows(rows: List<MessageEntity>): Boolean {
        val distinct = rows.distinctBy { it.id }
        if (distinct.isEmpty()) return false
        val mediaCleanup = runCatching { mediaCleanupFor(distinct) }.getOrNull()
        val erasedIds = eraser.eraseMessages(distinct.map { it.id })
        if (erasedIds.isEmpty()) {
            Timber.w("E2E: edit/delete batch erase did not complete")
            return false
        }
        for (id in erasedIds) conversationDao.clearPinnedMessageIfMessage(id)
        for (conversationId in distinct.map { it.conversationId }.distinct()) {
            conversationDao.recomputeUnreadCount(conversationId)
            messageDao.refreshConversationPreview(conversationId)
        }
        mediaCleanup?.let { runCatching { it() } }
        return erasedIds.size == distinct.size
    }

    /**
     * The Relay-owned copies a media delete must also remove,
     * as a deferred action (run after the batch erase succeeds):
     * chunk reassembly/preview caches, the retained chunk
     * source, and the per-file key rows — including keys naming
     * the deleted UUIDs whose parts never arrived — so a deleted
     * transfer cannot be re-served to a key/chunk request
     * afterwards. Copies outside Relay (exports, screenshots,
     * other apps) are not ours to erase; delete-for-everyone is
     * cooperative.
     */
    private suspend fun mediaCleanupFor(rows: List<MessageEntity>): (suspend () -> Unit)? {
        val dao = attachmentDao ?: return null
        val transferIds = mutableSetOf<String>()
        val fileIds = mutableListOf<String>()
        for (row in rows) {
            for (attachment in dao.findForMessage(row.id)) {
                parseChunkTransfer(attachment.fileName)?.let { transferIds += it.transferId }
                val fileId = RelayMediaFilename.parse(attachment.fileName) ?: continue
                fileIds += fileId
                val keyName = mediaKeys?.get(fileId)?.fileName
                parseChunkTransfer(keyName)?.let { transferIds += it.transferId }
            }
        }
        val e2eIds = rows.mapNotNull { it.e2eMessageId }.distinct()
        if (transferIds.isEmpty() && fileIds.isEmpty() && e2eIds.isEmpty()) return null
        return {
            for (transferId in transferIds) {
                retainedChunks?.delete(transferId)
                val dir = context?.let { File(it.cacheDir, "chunked_media") }
                dir?.listFiles()
                    ?.filter { it.name.startsWith("$transferId.") }
                    ?.forEach { runCatching { it.delete() } }
            }
            for (fileId in fileIds) mediaKeys?.delete(fileId)
            for (e2eId in e2eIds) mediaKeys?.deleteForMessageId(e2eId)
        }
    }

    companion object {
        /** The pending-table scope of a 1:1 thread with [address]. */
        fun scopeOneToOne(address: String): String = "1:1:${address.canonicalPhone()}"

        /** The pending-table scope of the encrypted group [groupIdHex]. */
        fun scopeGroup(groupIdHex: String): String = "group:${groupIdHex.lowercase()}"
    }
}
