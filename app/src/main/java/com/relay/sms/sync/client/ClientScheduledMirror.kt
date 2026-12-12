/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.ScheduledMessageEntity
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.model.ScheduledState
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.toStoredString
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 72 — the tablet's mirror of the hub phone's pending
 * schedules: the `scheduled_messages` snapshot and the live
 * `scheduled_message_new` / `scheduled_message_cancelled` frames
 * land in the tablet's own scheduled table, so its Scheduled
 * Messages screen shows the phone's schedules through the flow it
 * already reads — the same rows, the same cancel / delete actions
 * as the phone shows.
 *
 * A mirrored row carries `client_message_id = "hub:<phone row
 * id>"` ([ScheduledMessage.hubKey]): the unique index dedups
 * re-deliveries, the prefix tells the cancel / retry / delete use
 * cases the row lives on the hub (cancel by row id, never retry),
 * and the client-mode screen filter (`clientMessageId != null`)
 * keeps mirrored rows visible while still hiding keyless hub-mode
 * leftovers. The mirrored row's conversation is the LOCAL row
 * resolved through the mirror's join key
 * ([ConversationDao.findByHubConversationId]), so its addresses
 * and vault masking come from the tablet's own tables.
 *
 * A mirrored row can never fire here: the send attempt defers in
 * client mode ([com.relay.sms.system.scheduler
 * .ScheduledSendAttempt] returns `DEFERRED` before touching the
 * row), and the hub phone owns the scheduler. An MMS schedule is
 * mirrored without its files (the frames carry no attachments) —
 * its body is the caption and may be empty for an image-only MMS.
 * The snapshot's `has_attachments` flag IS kept, as the marker in
 * `attachments_json` ([ScheduledMessage.HUB_ATTACHMENTS_MARKER]),
 * so the Scheduled screen and the thread's inline item show the
 * attachment placeholder instead of an empty bubble; the live
 * frame carries no flag, so a live upsert preserves whatever the
 * snapshot last said.
 *
 * Best-effort throughout, like the presence snapshot: a
 * non-numeric id, an unknown conversation, or a throwing DAO drops
 * that entry (or the frame) silently — the next snapshot re-sends
 * the full state, and it is the reconciler. The snapshot replaces
 * the mirrored set wholesale (rows the phone no longer lists are
 * pruned); a live NEW upserts one row, a live CANCELLED deletes
 * one row.
 */
@Singleton
class ClientScheduledMirror @Inject constructor(
    private val scheduledDao: ScheduledMessageDao,
    private val conversationDao: ConversationDao,
) {

    /**
     * One `scheduled_messages` snapshot: the phone's full pending
     * set replaces the tablet's mirrored set wholesale. Rows the
     * phone no longer lists are pruned; rows it still lists are
     * upserted, keeping their local id (so the screen's rows keep
     * their identity across reconnects). A row whose conversation
     * is not mirrored yet drops silently — the snapshot is sent
     * after `sync_complete`, so the conversations are mirrored by
     * the time it lands, like `custom_categories`.
     */
    suspend fun applySnapshot(entries: List<SyncProtocol.ScheduledMessageEntry>) {
        val resolved = entries.mapNotNull { entry ->
            resolve(
                entry.messageId,
                entry.conversationId,
                entry.body,
                entry.sendAt,
                entry.hasAttachments,
                recurrence = entry.recurrence?.toStoredString(entry.sendAt),
                recurrenceAuthoritative = true,
            )
        }
        val existing = runCatching {
            scheduledDao.findByClientMessageIdPrefix(ScheduledMessage.HUB_KEY_PREFIX)
        }.getOrNull() ?: return
        val existingByKey = existing.associateBy { it.clientMessageId }
        val wantedKeys = resolved.map { it.key }.toSet()
        for (row in existing) {
            if (row.clientMessageId !in wantedKeys) {
                runCatching { scheduledDao.delete(row.id) }
            }
        }
        for (entry in resolved) {
            runCatching { scheduledDao.upsert(toEntity(entry, existingByKey[entry.key])) }
        }
    }

    /**
     * One live `scheduled_message_new`: the phone just created
     * this schedule. Upserts the mirrored row, keeping its local
     * id when the key is already known (a re-delivered frame
     * refreshes the row instead of duplicating it).
     */
    suspend fun applyNew(value: SyncProtocol.ScheduledMessageNew) {
        // No `has_attachments` on the live frame: null keeps
        // whatever the snapshot last stored (see [toEntity]).
        val entry = resolve(
            value.messageId,
            value.conversationId,
            value.body,
            value.sendAt,
            null,
            recurrence = value.recurrence?.toStoredString(value.sendAt),
            recurrenceAuthoritative = false,
        ) ?: return
        val previous = runCatching {
            scheduledDao.findByClientMessageId(entry.key)
        }.getOrNull()
        runCatching { scheduledDao.upsert(toEntity(entry, previous)) }
    }

    /**
     * One live `scheduled_message_cancelled`: the phone's schedule
     * with this row id is gone. Deletes the mirrored row; an
     * unknown id deletes nothing (the row was already gone, or
     * never mirrored).
     */
    suspend fun applyCancelled(messageId: String) {
        if (messageId.toLongOrNull() == null) return
        runCatching {
            scheduledDao.deleteByClientMessageId(ScheduledMessage.hubKey(messageId))
        }
    }

    /**
     * One snapshot entry / live frame, resolved to a local row:
     * the hub conversation id becomes the LOCAL conversation, and
     * the key becomes the mirror key. Null for a non-numeric id,
     * a non-numeric conversation id, or an unresolvable
     * conversation — that one entry drops silently, never the
     * whole frame.
     */
    private suspend fun resolve(
        messageId: String,
        conversationId: String,
        body: String,
        sendAt: Long,
        hasAttachments: Boolean?,
        recurrence: String? = null,
        recurrenceAuthoritative: Boolean = false,
    ): ResolvedEntry? {
        if (messageId.toLongOrNull() == null) return null
        val hubConversationId = conversationId.toLongOrNull() ?: return null
        val row = runCatching {
            conversationDao.findByHubConversationId(hubConversationId)
        }.getOrNull() ?: return null
        return ResolvedEntry(
            ScheduledMessage.hubKey(messageId),
            row,
            body,
            sendAt,
            hasAttachments,
            recurrence,
            recurrenceAuthoritative,
        )
    }

    /**
     * The entity for one resolved entry: the local conversation's
     * addresses, the hub's body + time, `PENDING` (the snapshot
     * and the live frame only ever name pending schedules). A
     * previous row keeps its id and creation time, so the screen's
     * row identity survives re-deliveries; a fresh row gets a new
     * id. A re-listed row resets to PENDING: the hub lists it, so
     * it is pending on the hub, whatever the tablet did with its
     * local copy since.
     */
    private fun toEntity(
        entry: ResolvedEntry,
        previous: ScheduledMessageEntity?,
    ): ScheduledMessageEntity {
        val base = previous ?: ScheduledMessageEntity(
            conversationId = entry.conversation.id,
            addressesCsv = entry.conversation.addressesCsv,
            body = entry.body,
            scheduledAt = entry.sendAt,
            createdAt = System.currentTimeMillis(),
            clientMessageId = entry.key,
        )
        return base.copy(
            conversationId = entry.conversation.id,
            addressesCsv = entry.conversation.addressesCsv,
            body = entry.body,
            scheduledAt = entry.sendAt,
            state = ScheduledState.PENDING,
            // The snapshot flag, kept as the marker (the files
            // stay on the phone). A live frame says nothing
            // (null): keep the previous row's marker, so a
            // re-delivered NEW cannot blank an image-only
            // schedule the snapshot already flagged.
            attachmentsJson = when (entry.hasAttachments) {
                true -> ScheduledMessage.HUB_ATTACHMENTS_MARKER
                false -> null
                null -> previous?.attachmentsJson
            },
            // Relay Pro — the snapshot is authoritative (absent =
            // one-time); a live frame from an older hub says
            // nothing, so keep the previous row's rule rather
            // than blanking a series the snapshot already named.
            recurrence = when {
                entry.recurrenceAuthoritative -> entry.recurrence
                entry.recurrence != null -> entry.recurrence
                else -> previous?.recurrence
            },
        )
    }

    /**
     * One resolved schedule: its mirror key, its local
     * conversation, its body + time, and the snapshot's
     * attachment flag (null from a live frame, which has none).
     */
    private data class ResolvedEntry(
        val key: String,
        val conversation: ConversationEntity,
        val body: String,
        val sendAt: Long,
        val hasAttachments: Boolean?,
        val recurrence: String? = null,
        val recurrenceAuthoritative: Boolean = false,
    )
}
