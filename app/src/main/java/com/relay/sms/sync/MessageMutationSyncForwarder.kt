/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * E2E edit/delete — forwards a mutation applied on the HUB phone
 * itself (the phone's own thread UI) to the linked devices: an
 * edit becomes a `message_updated` broadcast, a deletion a
 * `message_deleted` broadcast plus a hub tombstone
 * ([DeletedMessageTombstones]) so a device that is offline right
 * now still learns about the deletion on its next sync.
 *
 * A linked device's own edit/delete does NOT come through here —
 * its session engine broadcasts the applied change to every
 * session (see SyncEngine.onMessageCommand), and the hub glue
 * records the tombstone there. The states watch is the third
 * path: it carries peer-originated edits/deletions (and any
 * hub-local change this forwarder missed) to connected sessions
 * whose watch covers the message.
 *
 * Best-effort throughout: the local mutation already landed, so
 * a failed forward must never throw back into the UI — a device
 * that misses the frame reconciles from the backfill/tombstone
 * replay on its next sync.
 */
@Singleton
class MessageMutationSyncForwarder @Inject constructor(
    /**
     * The server as a [dagger.Lazy], like
     * [ChatBackgroundSyncForwarder]: the thread UI reaches this
     * forwarder through a Hilt entry point, and the server
     * reaches back through its message source — deferring the
     * server's resolution keeps the graph acyclic. Do NOT
     * "simplify" this back to an eager [SyncServer].
     */
    private val server: dagger.Lazy<SyncServer>,
    @ApplicationContext context: Context,
) {
    private val tombstones = DeletedMessageTombstones(context.filesDir)

    /** Broadcasts an applied edit (new body + edited markers) to every session. */
    suspend fun onMessageEdited(updated: SyncProtocol.MessageUpdated) {
        runCatching { server.get().broadcastMessageUpdated(updated) }
            .onFailure { Timber.w(it, "MessageMutationSyncForwarder: edit forward failed") }
    }

    /**
     * Records the hub tombstone for an applied deletion and
     * broadcasts `message_deleted` to every session. The
     * tombstone is recorded even when the server is off — the
     * device that reconnects later is exactly who needs it.
     */
    suspend fun onMessageDeleted(messageId: Long, conversationId: Long) {
        runCatching { tombstones.record(messageId, conversationId) }
            .onFailure { Timber.w(it, "MessageMutationSyncForwarder: tombstone record failed") }
        runCatching {
            server.get().broadcastMessageDeleted(
                SyncProtocol.MessageDeleted(
                    messageId = messageId.toString(),
                    conversationId = conversationId.toString(),
                ),
            )
        }.onFailure { Timber.w(it, "MessageMutationSyncForwarder: delete forward failed") }
    }

    /**
     * Batch twin of [onMessageDeleted]: records a tombstone per
     * row, then broadcasts ONE `messages_deleted` frame carrying
     * every row of the deleted transfer/group, so linked devices
     * drop it in a single update. A single row keeps the plain
     * `message_deleted` frame.
     */
    suspend fun onMessagesDeleted(rows: List<Pair<Long, Long>>) {
        val distinct = rows.distinct()
        if (distinct.isEmpty()) return
        if (distinct.size == 1) {
            onMessageDeleted(distinct[0].first, distinct[0].second)
            return
        }
        for ((messageId, conversationId) in distinct) {
            runCatching { tombstones.record(messageId, conversationId) }
                .onFailure { Timber.w(it, "MessageMutationSyncForwarder: tombstone record failed") }
        }
        val rows = distinct.map { (messageId, conversationId) ->
            SyncProtocol.MessageDeleted(
                messageId = messageId.toString(),
                conversationId = conversationId.toString(),
            )
        }
        runCatching {
            // Batch first: current clients remove the whole set
            // in one update. The per-row frames follow for older
            // linked clients that do not know the batch frame —
            // current clients already dropped the rows, so each
            // single lands as a no-op there.
            server.get().broadcastMessagesDeleted(SyncProtocol.MessagesDeleted(rows))
            for (row in rows) server.get().broadcastMessageDeleted(row)
        }.onFailure { Timber.w(it, "MessageMutationSyncForwarder: batch delete forward failed") }
    }
}
