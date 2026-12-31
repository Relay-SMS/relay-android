/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import android.content.Context
import android.util.Base64
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.repository.SyncedConversationResult
import com.relay.sms.data.repository.SyncedMessageResult
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.sync.DeletedMessageTombstones
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedConversation
import com.relay.sms.sync.SyncedMessage
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Client mode — the narrow surface the sync engine needs from the
 * message store: upsert synced rows, patch a live-mutable message,
 * delete a synced conversation, prune the snapshot. The engine talks
 * wire types in and gets local ids out; the mapping to the data
 * module's parsed DTOs happens here ([WireMappers]), so the engine
 * never sees a Long id it did not ask for.
 *
 * The implementation delegates the upserts to
 * [ConversationMirror] (the single write path — seam S1); prune /
 * delete / patch go straight to the DAOs, since they need no
 * conversation touch.
 */
interface ClientMirror {

    /**
     * Upserts one synced conversation. Null when the wire id does
     * not parse — the row is dropped, never stored under a wrong key.
     */
    suspend fun upsertSyncedConversation(wire: SyncedConversation): SyncedConversationResult?

    /**
     * Upserts one synced message. Null when the wire id does not
     * parse.
     */
    suspend fun upsertSyncedMessage(wire: SyncedMessage): SyncedMessageResult?

    /**
     * Applies a partial `message_updated`: only the fields present
     * in the frame change. A removed reaction rides as
     * `reaction_removed` (a null `reaction` is omitted on encode, so
     * it cannot mean "removed"). No-op when the message is unknown
     * (not synced yet) or the id does not parse.
     */
    suspend fun applyMessageUpdated(update: SyncProtocol.MessageUpdated)

    /**
     * Applies a `message_deleted`: drops the local copy and
     * remembers a tombstone so a stale batch cannot resurrect
     * it. No-op when the message is unknown (the tombstone is
     * still recorded). The default keeps existing fakes
     * compiling; the real adapter overrides it.
     */
    suspend fun applyMessageDeleted(deleted: SyncProtocol.MessageDeleted) = Unit

    /**
     * Applies a `messages_deleted` batch: every row drops in one
     * statement so the thread never renders a half-deleted
     * transfer. Default: one by one (fakes).
     */
    suspend fun applyMessagesDeleted(deleted: SyncProtocol.MessagesDeleted) {
        for (row in deleted.messages) applyMessageDeleted(row)
    }

    /**
     * Points one reply at its target after the target landed late
     * (the stream is newest-first, so a reply routinely arrives
     * before the message it quotes). No-op when either row is
     * unknown, or the reply already points at the target.
     */
    suspend fun resolveReplyTarget(localMessageId: Long, localTargetId: Long)

    /**
     * Deletes one synced conversation by hub id, with its messages
     * (FK cascade) and its walk frontier. No-op when unknown.
     */
    suspend fun deleteSyncedConversation(hubConversationId: Long)

    /**
     * Snapshot prune: deletes every locally mirrored conversation
     * whose hub id is absent from [keepHubIds] (the snapshot just
     * received — deletions included, there is no tombstone feed).
     * Returns the number of conversations pruned.
     */
    suspend fun pruneSyncedConversations(keepHubIds: Set<Long>): Int
}

/**
 * Client mode — the [ClientMirror] backed by the real store:
 * [ConversationMirror] for the upserts, the DAOs for prune /
 * delete / patch.
 *
 * E2E (design §9.4): the client never probes, never holds keys,
 * never encrypts — it only stores and renders flags. The message
 * flags land on the Room mirror via [ConversationMirror]; the
 * conversation flag is DERIVED into the local peer state instead
 * (there is no `encrypted` column on the conversation row): an
 * `encrypted` frame records its peer as ENCRYPTED — every member
 * of a group, each with groupCapable set — with no keys attached,
 * so the thread UI reads the same peer state on the client as on
 * the hub. A derived row is state only — it can never encrypt
 * (there is no session behind it) and the client never probes
 * from it.
 */
@Singleton
class ConversationMirrorAdapter @Inject constructor(
    private val mirror: ConversationMirror,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val syncStateStore: SyncStateStore,
    // The E2E peer state, or null in tests (which never need a
    // derived peer row — the conversation flag is then stored
    // nowhere, as before).
    private val e2ePeerRepository: E2ePeerRepository? = null,
    @ApplicationContext private val context: Context? = null,
) : ClientMirror {

    override suspend fun upsertSyncedConversation(
        wire: SyncedConversation,
    ): SyncedConversationResult? {
        val data = wire.toData() ?: return null
        val result = mirror.upsertSyncedConversation(data)
        // Every synced conversation gets a frontier row (incomplete
        // by default) so gap-fill can find it — including ones whose
        // stream batches never arrived.
        syncStateStore.ensureConversationState(data.hubConversationId)
        // E2E (§9.4): derive the peer state from the synced flag, in
        // BOTH directions — 1:1 and groups. An encrypted frame
        // records ENCRYPTED; a plain frame drops a derived ENCRYPTED
        // row back to UNKNOWN, so the list badge clears when the
        // hub's session lapses. A group frame marks EVERY member:
        // the group state (E2eGroupState.derive) reads Encrypted
        // only when every member is ENCRYPTED and group-capable, so
        // the tablet mirrors the hub's group flag onto each member's
        // row — and clears both flags on a plain group frame, so a
        // group that lapses stops deriving Encrypted. Either way the
        // row is only written when it disagrees — a re-sync must not
        // rewrite it on every snapshot. The peer key is the
        // normalized number, like the hub's own peer rows. The row
        // carries state only, no keys: the client never encrypts, it
        // only renders the badge.
        val peerRepository = e2ePeerRepository
        if (peerRepository != null && data.addresses.isNotEmpty()) {
            if (data.addresses.size == 1) {
                val address = PhoneAddress.of(data.addresses.first()).normalized
                val current = peerRepository.state(address)
                if (data.encrypted && current != E2ePeerState.ENCRYPTED) {
                    peerRepository.setState(address, E2ePeerState.ENCRYPTED)
                } else if (!data.encrypted && current == E2ePeerState.ENCRYPTED) {
                    peerRepository.setState(address, E2ePeerState.UNKNOWN)
                }
            } else {
                for (address in data.addresses.map { PhoneAddress.of(it).normalized }.distinct()) {
                    val current = peerRepository.state(address)
                    if (data.encrypted) {
                        if (current != E2ePeerState.ENCRYPTED) {
                            peerRepository.setState(address, E2ePeerState.ENCRYPTED)
                        }
                        if (!peerRepository.isGroupCapable(address)) {
                            peerRepository.setGroupCapable(address, true)
                        }
                    } else {
                        if (current == E2ePeerState.ENCRYPTED) {
                            peerRepository.setState(address, E2ePeerState.UNKNOWN)
                        }
                        if (peerRepository.isGroupCapable(address)) {
                            peerRepository.setGroupCapable(address, false)
                        }
                    }
                }
            }
        }
        return result
    }

    /**
     * E2E edit/delete — deletions this device has applied,
     * remembered so a stale batch / `message_new` arriving after
     * the `message_deleted` cannot resurrect the row. Persisted
     * in the files dir when a context is available (tests keep
     * it in memory).
     */
    private val tombstones by lazy { DeletedMessageTombstones(context?.filesDir) }

    override suspend fun upsertSyncedMessage(wire: SyncedMessage): SyncedMessageResult? {
        val data = wire.toData() ?: return null
        // E2E edit/delete — a tombstoned hub id was deleted on
        // the hub; a stale copy of it must never land again.
        if (runCatching { tombstones.contains(data.hubMessageId) }.getOrDefault(false)) {
            return null
        }
        writeSyncThumbs(data.attachments)
        return mirror.upsertSyncedMessage(data)
    }

    private fun writeSyncThumbs(
        attachments: List<com.relay.sms.data.repository.SyncedAttachmentData>,
    ) {
        val ctx = context ?: return
        for (attachment in attachments) {
            val encoded = attachment.thumbBase64 ?: continue
            runCatching {
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                val isJpegThumb = bytes.size in 4..2048 &&
                    bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
                if (!isJpegThumb) {
                    return@runCatching
                }
                val chunk = attachment.fileName?.let(::parseMediaChunk)
                val out = if (chunk != null && chunk.index == 1) {
                    File(ctx.cacheDir, "chunked_media/${chunk.transferId}.thumb.jpg")
                } else if (attachment.mimeType.startsWith("video/")) {
                    File(ctx.cacheDir, "sync_thumbs/${attachment.hubAttachmentId}.jpg")
                } else {
                    return@runCatching
                }
                out.parentFile?.mkdirs()
                val tmp = File(out.parentFile, "${out.name}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    override suspend fun applyMessageUpdated(update: SyncProtocol.MessageUpdated) {
        val hubId = parseHubId(update.messageId) ?: return
        val existing = messageDao.findByHubMessageId(hubId) ?: return
        val direction = existing.direction
        // Read proof is terminal and monotonic: a late watchdog
        // FAILED frame must never demote a row the peer already
        // read (Kristin 2026-12-23, desktop Failed vs phone Read).
        val mergedReadAt = update.readAt ?: existing.readAt
        val readProven = direction == com.relay.sms.domain.model.MessageDirection.OUTGOING &&
            mergedReadAt != null
        messageDao.update(
            existing.copy(
                status = if (readProven) {
                    com.relay.sms.domain.model.MessageStatus.DELIVERED
                } else {
                    update.status?.let { parseMessageStatus(it, direction) }
                        ?: existing.status
                },
                errorCode = when {
                    readProven -> null
                    update.errorCodeCleared -> null
                    update.errorCode != null -> update.errorCode
                    else -> existing.errorCode
                },
                reactionEmoji = when {
                    update.reactionRemoved -> null
                    update.reaction != null -> update.reaction
                    else -> existing.reactionEmoji
                },
                // Round 54 — the author rides with the reaction: a set
                // carries the hub's author (absent = the hub user's
                // own or unknown — both read as the hub's fields say),
                // a removal clears the author with the emoji. An
                // author-only frame (no reaction change) leaves the
                // stored author alone.
                reactionByAddress = when {
                    update.reactionRemoved -> null
                    update.reaction != null -> update.reactionBy
                    else -> existing.reactionByAddress
                },
                reactionIsOwn = when {
                    update.reactionRemoved -> false
                    update.reaction != null -> update.reactionIsOwn ?: false
                    else -> existing.reactionIsOwn
                },
                read = update.read ?: existing.read,
                starred = update.starred ?: existing.starred,
                // Round 69 — the first-read time rides the partial
                // update when a receipt lands. Absent means
                // "unchanged": a frame without read_at never clears
                // a stored read time (the hub stamps it once and
                // never rewrites it, so a present value is always
                // the first read).
                readAt = update.readAt ?: existing.readAt,
                // E2E edit/delete — an edit rides the partial
                // update as body + edited markers, applied only
                // when its revision is at least the stored one:
                // a stale frame must never revert a newer edit.
                body = if (update.body != null &&
                    (update.editRevision ?: existing.editRevision) >= existing.editRevision
                ) {
                    update.body
                } else {
                    existing.body
                },
                editedAt = if ((update.editRevision ?: existing.editRevision) >=
                    existing.editRevision
                ) {
                    update.editedAt ?: existing.editedAt
                } else {
                    existing.editedAt
                },
                editRevision = maxOf(
                    update.editRevision ?: existing.editRevision,
                    existing.editRevision,
                ),
                e2eMessageId = update.e2eMessageId ?: existing.e2eMessageId,
                // Direct bolt: literal true stamps, absent/false
                // never clears (monotonic, like desktop).
                viaDirect = existing.viaDirect || update.viaDirect == true,
            ),
        )
    }

    override suspend fun applyMessageDeleted(deleted: SyncProtocol.MessageDeleted) {
        applyMessagesDeleted(SyncProtocol.MessagesDeleted(listOf(deleted)))
    }

    override suspend fun applyMessagesDeleted(deleted: SyncProtocol.MessagesDeleted) {
        val localIds = mutableListOf<Long>()
        for (row in deleted.messages) {
            val hubId = parseHubId(row.messageId) ?: continue
            val hubConversationId = parseHubId(row.conversationId) ?: 0L
            // The tombstone lands first: even when the row is
            // unknown here, a stale copy arriving later must be
            // dropped.
            runCatching { tombstones.record(hubId, hubConversationId) }
            messageDao.findByHubMessageId(hubId)?.let { localIds += it.id }
        }
        if (localIds.isEmpty()) return
        // One statement for the whole set: observers emit once,
        // with the transfer/group already gone.
        for (batch in localIds.chunked(SQLITE_HOST_PARAM_LIMIT)) {
            messageDao.deleteByIds(batch)
        }
        for (id in localIds) conversationDao.clearPinnedMessageIfMessage(id)
    }

    override suspend fun resolveReplyTarget(localMessageId: Long, localTargetId: Long) {
        val existing = messageDao.findById(localMessageId) ?: return
        if (existing.replyToMessageId == localTargetId) return
        messageDao.update(existing.copy(replyToMessageId = localTargetId))
    }

    override suspend fun deleteSyncedConversation(hubConversationId: Long) {
        val row = conversationDao.findByHubConversationId(hubConversationId) ?: return
        // Messages + attachments follow by FK cascade; the pin lives
        // on the row itself, so it goes with it.
        conversationDao.delete(row.id)
        syncStateStore.deleteConversationState(hubConversationId)
    }

    override suspend fun pruneSyncedConversations(keepHubIds: Set<Long>): Int {
        val local = conversationDao.hubConversationIds()
        var pruned = 0
        for (hubId in local) {
            if (hubId !in keepHubIds) {
                deleteSyncedConversation(hubId)
                pruned++
            }
        }
        return pruned
    }

    private companion object {
        /** Host parameters per IN list (SQLite variable limit headroom). */
        const val SQLITE_HOST_PARAM_LIMIT = 400
    }
}
