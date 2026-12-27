/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Offline edit/delete backfill (E2E edit/delete slice): an edit or
 * a deletion that lands while a linked device is offline never
 * reaches it through the reconnect delta — the delta only carries
 * NEW messages (above the client's cursor), and the live states
 * watch only observes ids pushed in the current session. Without
 * a backfill the device would keep showing the pre-edit body, or
 * a message everyone else deleted, indefinitely.
 *
 * After the initial stream of a FULL-mode sync this pushes:
 *
 *  - one `message_deleted` per recorded hub tombstone
 *    ([SyncMessageSource.deletedMessageTombstones]) — deletions
 *    made on the phone or from a linked device while this device
 *    was away. Sent on a fresh sync too: the stream itself omits
 *    deleted messages, but a client holding a stale copy (its
 *    cursor was reset) still needs the deletion, and applying a
 *    tombstone for a message it never held is a no-op.
 *  - after a reconnect delta only, one `message_updated` per
 *    edited message at or below the client's cursor, carrying
 *    the current body / edited_at / edit_revision /
 *    e2e_message_id. A fresh sync needs none: every message
 *    streams with its current edited state. The scan is bounded
 *    to the newest [MAX_BACKFILL_PAGES] pages per conversation
 *    (an edit the user just made sits near the top); an older
 *    edit below the bound reconciles on the next full sync.
 *    Re-sending an edit the client already applied is harmless:
 *    receivers ignore a revision they already hold.
 *
 * Extracted from [SyncEngine] rather than added to it: the
 * engine is already at Detekt's LargeClass ceiling.
 */
internal class MessageMutationBackfill(
    private val source: SyncMessageSource,
    private val send: suspend (String) -> Unit,
    /**
     * Vault conversation sync — whether this session declared
     * `supports_vault_conversations`. A non-declaring session
     * gets no Vault tombstone replay (the conversation id
     * itself would leak); its copy already left through the
     * live `conversation_deleted` diff or the snapshot prune.
     */
    private val supportsVaultConversations: Boolean = false,
) {
    /**
     * Pushes the backfill frames after a FULL-mode initial
     * stream. [sinceId] is the client's cursor (0 = fresh sync,
     * tombstones only).
     */
    suspend fun backfillAfterSync(conversations: List<SyncedConversation>, sinceId: Long) {
        // Tombstones replay as batch frames: a deleted HD
        // transfer's chunk rows must leave a reconnecting device
        // in one update, not one frame per chunk.
        val tombstones = source.deletedMessageTombstones().filter { tombstone ->
            supportsVaultConversations ||
                tombstone.conversationId.toLongOrNull()?.let { conversationId ->
                    !runCatching { source.isVaultConversation(conversationId) }
                        .getOrDefault(true)
                } ?: true
        }
        for (batch in tombstones.chunked(TOMBSTONE_BATCH_SIZE)) {
            if (batch.size == 1) {
                send(SyncProtocol.encodeMessageDeleted(batch[0]))
            } else {
                send(SyncProtocol.encodeMessagesDeleted(SyncProtocol.MessagesDeleted(batch)))
            }
        }
        if (sinceId <= 0L) return
        for (conversation in conversations) {
            backfillEdited(conversation, sinceId)
        }
    }

    /** Pushes one `message_updated` per edited message at or below [sinceId]. */
    private suspend fun backfillEdited(conversation: SyncedConversation, sinceId: Long) {
        val conversationId = conversation.id.toLongOrNull() ?: return
        var beforeId: Long? = sinceId + 1
        var pages = 0
        while (beforeId != null && pages < MAX_BACKFILL_PAGES) {
            val page = source.messagesBefore(
                conversationId,
                beforeId,
                SyncEngine.MESSAGE_BATCH_SIZE,
            )
            for (message in page) {
                if (message.editedAt != null) {
                    send(
                        SyncProtocol.encodeMessageUpdated(
                            SyncProtocol.MessageUpdated(
                                messageId = message.id,
                                conversationId = conversation.id,
                                body = message.body,
                                editedAt = message.editedAt,
                                editRevision = message.editRevision,
                                e2eMessageId = message.e2eMessageId,
                            ),
                        ),
                    )
                }
            }
            beforeId = nextBeforeId(page)
            pages++
        }
    }

    /**
     * The `before_id` for the page below [page], or null when the
     * thread is exhausted below it (a short page is the tail).
     */
    private fun nextBeforeId(page: List<SyncedMessage>): Long? {
        if (page.isEmpty() || page.size < SyncEngine.MESSAGE_BATCH_SIZE) return null
        return page.last().id.toLongOrNull()
    }

    companion object {
        /** Pages scanned per conversation looking for edited messages. */
        const val MAX_BACKFILL_PAGES: Int = 3

        /** Tombstones per `messages_deleted` replay frame. */
        const val TOMBSTONE_BATCH_SIZE: Int = 500
    }
}

/**
 * Runs one `edit_message` / `delete_message` (E2E edit/delete):
 * the source validates and applies it, the originator is answered
 * with `action_result` (echoing the message id and, when the hub
 * resolved it, the conversation id — the request frames carry
 * only the message id), and on success the resulting
 * `message_updated` / `message_deleted` is broadcast through
 * [broadcastFrame] to every session that may see the
 * conversation (a Vault mutation reaches declaring sessions
 * only), the originator included, so
 * it reconciles from the same frame as the other linked devices.
 * Without a broadcast (unit tests, no server) the frame goes to
 * the originator only. An unparseable message id and a thrown
 * error answer a failed `action_result`, never a crash — the
 * socket stays up. File scope, like the other runners: the class
 * is at the Detekt function limit.
 */
internal suspend fun runMessageMutation(
    send: suspend (String) -> Unit,
    broadcastFrame: (suspend (String) -> Unit)?,
    action: String,
    messageIdRaw: String,
    call: suspend (messageId: Long) -> MessageMutationResult,
) {
    val messageId = messageIdRaw.toLongOrNull()
    val outcome = try {
        if (messageId == null) {
            MessageMutationResult(
                ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Message not found.",
                ),
            )
        } else {
            call(messageId)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Timber.w(t, "SyncEngine: action $action failed")
        MessageMutationResult(
            ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The action could not be applied.",
            ),
        )
    }
    runCatching {
        send(
            SyncProtocol.encodeActionResult(
                SyncProtocol.ActionResult(
                    action = action,
                    conversationId = outcome.conversationId?.toString(),
                    messageId = messageIdRaw,
                    ok = outcome.result.ok,
                    code = outcome.result.code,
                    message = outcome.result.message,
                ),
            ),
        )
    }
    val frames = mutableListOf<String>()
    outcome.updated?.let { frames += SyncProtocol.encodeMessageUpdated(it) }
    if (frames.isEmpty() && outcome.deletedMessages.isNotEmpty()) {
        val rows = outcome.deletedMessages
        // Batch first (one update on current clients), then the
        // per-row frames older linked clients understand.
        if (rows.size > 1) {
            frames += SyncProtocol.encodeMessagesDeleted(SyncProtocol.MessagesDeleted(rows))
        }
        frames += rows.map { SyncProtocol.encodeMessageDeleted(it) }
    }
    if (frames.isEmpty()) {
        outcome.deleted?.let { frames += SyncProtocol.encodeMessageDeleted(it) }
    }
    for (frame in frames) {
        runCatching { broadcastFrame?.invoke(frame) ?: send(frame) }
    }
}
