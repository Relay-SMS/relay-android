/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.scheduler.RecurrenceRule
import com.relay.sms.domain.sync.ScheduledSyncSink
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 72 — the [ScheduledSyncSink] backed by the LAN server: a
 * phone-created schedule becomes one `scheduled_message_new`
 * frame, a cancelled or deleted one becomes one
 * `scheduled_message_cancelled` frame, broadcast to every
 * authenticated session. The mirror of [PresenceSyncForwarder]
 * (round 69).
 *
 * The forwarder builds the frame (the phone's scheduled-row id and
 * the hub conversation id as decimal strings, the body, the
 * scheduled time, `state` always `"pending"`) and hands it to
 * [SyncServer.broadcastScheduledMessageNew] /
 * [SyncServer.broadcastScheduledMessageCancelled], which are
 * themselves no-ops when the server is not running. The whole
 * forward is wrapped in [runCatching]: the scheduling use cases
 * must never see a throw from here — a linked device that misses
 * a NEW or a CANCELLED learns the truth from the next
 * `scheduled_messages` snapshot, so a failed forward is invisible,
 * not fatal.
 *
 * Lives in the sync package (the server's side) and imports the
 * domain sink interface — the same direction as
 * [PresenceSyncForwarder]'s E2E import, so no new package
 * direction is introduced.
 */
@Singleton
class ScheduledSyncForwarder @Inject constructor(
    /**
     * Round 72 CI fix — the server as a [dagger.Lazy]: the
     * scheduling use case reaches this forwarder through
     * [ScheduledSyncSink], and the server reaches that use case
     * back through its own message source, so an eager server
     * here is a Dagger dependency cycle. The server is only
     * ever touched at runtime — a schedule created or
     * cancelled, long after the graph is built — so deferring
     * its resolution breaks the cycle without changing
     * behaviour. Do NOT "simplify" this back to an eager
     * [SyncServer].
     */
    private val server: dagger.Lazy<SyncServer>,
) : ScheduledSyncSink {

    override suspend fun onScheduledCreated(
        messageId: Long,
        conversationId: Long,
        body: String,
        sendAt: Long,
    ) {
        onScheduledCreated(messageId, conversationId, body, sendAt, recurrence = null)
    }

    override suspend fun onScheduledCreated(
        messageId: Long,
        conversationId: Long,
        body: String,
        sendAt: Long,
        recurrence: RecurrenceRule?,
    ) {
        runCatching {
            server.get().broadcastScheduledMessageNew(
                SyncProtocol.ScheduledMessageNew(
                    messageId = messageId.toString(),
                    conversationId = conversationId.toString(),
                    body = body,
                    sendAt = sendAt,
                    state = PENDING_STATE,
                    recurrence = recurrence?.toWire(),
                ),
            )
        }
    }

    override suspend fun onScheduledCancelled(messageId: Long) {
        runCatching {
            server.get().broadcastScheduledMessageCancelled(
                SyncProtocol.ScheduledMessageCancelled(
                    messageId = messageId.toString(),
                ),
            )
        }
    }

    private companion object {
        /** Round 71 — the only `state` a live scheduled frame ever carries. */
        const val PENDING_STATE = "pending"
    }
}
