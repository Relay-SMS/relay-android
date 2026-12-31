/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.model

/**
 * Slice 2 — the live-mutable slice of one message: what the sync
 * states watch compares to decide whether a `message_updated` push
 * is due. No attachments — just the fields that can change
 * after a message was first synced.
 *
 * E2E edit/delete — [body] / [editedAt] / [editRevision] /
 * [e2eMessageId] join the watch so an edit landing on the hub
 * pushes the new body to linked devices; the sync layer only
 * forwards the body when the revision moved.
 */
data class MessageState(
    val id: Long,
    val conversationId: Long,
    val status: Message.Status,
    val reactionEmoji: String?,
    /** Round 54 — the reactor's raw address (`null` = own or unknown). */
    val reactionByAddress: String? = null,
    /** Round 54 — `true` only when the reaction is ours. */
    val reactionIsOwn: Boolean = false,
    val read: Boolean,
    val starred: Boolean,
    /**
     * Round 69 — when the peer first read this outgoing message,
     * epoch millis, or null when never read. First-read only: the
     * stamp query only writes it while it is null, so the states
     * watch sees at most one null → value transition per message.
     */
    val readAt: Long? = null,
    /** E2E edit/delete — the stored body (forwarded only on a revision change). */
    val body: String = "",
    /** E2E edit/delete — last edit time, epoch millis; null = never edited. */
    val editedAt: Long? = null,
    /** E2E edit/delete — edit revision; 0 = never edited. */
    val editRevision: Int = 0,
    /** E2E edit/delete — the stable E2E identity, null for plain / legacy rows. */
    val e2eMessageId: String? = null,
    /** Terminal send error (watchdog/ambiguous vs definite); null = none/cleared. */
    val errorCode: Int? = null,
    /** Direct bolt — stamped once on direct ack; watch pushes `via_direct`. */
    val viaDirect: Boolean = false,
)
