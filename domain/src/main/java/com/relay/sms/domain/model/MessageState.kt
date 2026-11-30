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
 * is due. No body, no attachments — just the fields that can change
 * after a message was first synced.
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
)
