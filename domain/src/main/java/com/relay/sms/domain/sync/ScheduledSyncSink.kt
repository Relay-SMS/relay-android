/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.sync

import com.relay.sms.domain.scheduler.RecurrenceRule

/**
 * Round 72 — the hub-side live scheduled-message sink: what the
 * phone tells its linked devices when a phone-created schedule
 * appears or disappears, without waiting for the next
 * (re)connect. The mirror of [com.relay.sms.domain.clientmode
 * .ClientSendGateway] in the other direction — the domain use
 * cases depend on this seam only, and the app module binds it to
 * the server-backed forwarder ([com.relay.sms.sync
 * .ScheduledSyncForwarder]), so the domain layer never sees the
 * wire layer. [NoOpScheduledSyncSink] is the default constructor
 * value, so existing tests keep compiling untouched.
 *
 * Only phone-created schedules cross here: a row carrying a
 * client key is a linked device's own schedule, which that device
 * already tracks by its key (reconciled via `message_scheduled` /
 * `message_new`) — the snapshot excludes it, and so does this
 * sink. A cancel crosses for every row the phone's own delete
 * path removes, including a desktop-initiated cancel by id: the
 * requesting session gets its `schedule_cancelled` ack, and every
 * OTHER linked device learns the removal from the broadcast.
 */
interface ScheduledSyncSink {

    /**
     * A phone-created schedule now exists: [messageId] is the
     * phone's scheduled-row id, [conversationId] the hub
     * conversation id, [body] the text (empty for an image-only
     * MMS schedule), [sendAt] the scheduled time in epoch millis.
     */
    suspend fun onScheduledCreated(
        messageId: Long,
        conversationId: Long,
        body: String,
        sendAt: Long,
    )

    /**
     * Relay Pro — [onScheduledCreated] with the schedule's
     * [recurrence], so linked devices render the repeat. The
     * default drops the rule; the server forwarder carries it on
     * the `scheduled_message_new` frame.
     */
    suspend fun onScheduledCreated(
        messageId: Long,
        conversationId: Long,
        body: String,
        sendAt: Long,
        recurrence: RecurrenceRule?,
    ) {
        onScheduledCreated(messageId, conversationId, body, sendAt)
    }

    /**
     * The schedule with the phone's row id [messageId] is gone —
     * cancelled on the phone, deleted from its Scheduled Messages
     * screen, or cancelled by a linked device by row id.
     */
    suspend fun onScheduledCancelled(messageId: Long)
}

/** The no-op [ScheduledSyncSink] used as a default constructor value. */
object NoOpScheduledSyncSink : ScheduledSyncSink {
    override suspend fun onScheduledCreated(
        messageId: Long,
        conversationId: Long,
        body: String,
        sendAt: Long,
    ) = Unit

    override suspend fun onScheduledCancelled(messageId: Long) = Unit
}
