/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.ColumnInfo
import com.relay.sms.domain.model.MessageStatus

/**
 * Slice 2 — one row of [MessageDao.observeStates]: the live-mutable
 * slice of a message. Projected straight out of SQL so the states
 * watch never loads attachments to learn that a status changed.
 * E2E edit/delete adds [body] / [editedAt] / [editRevision] /
 * [e2eMessageId] so an edit pushes the new body to linked devices.
 */
data class MessageStateRow(
    val id: Long,
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    val status: MessageStatus,
    @ColumnInfo(name = "reaction_emoji") val reactionEmoji: String?,
    @ColumnInfo(name = "reaction_by_address") val reactionByAddress: String?,
    @ColumnInfo(name = "reaction_is_own") val reactionIsOwn: Boolean,
    val read: Boolean,
    val starred: Boolean,
    /** Round 69 — the peer's first-read time (epoch millis), or null while unread. */
    @ColumnInfo(name = "read_at") val readAt: Long? = null,
    /** E2E edit/delete — the stored body (forwarded only on a revision change). */
    val body: String = "",
    /** E2E edit/delete — last edit time (epoch millis), or null while never edited. */
    @ColumnInfo(name = "edited_at") val editedAt: Long? = null,
    /** E2E edit/delete — edit revision; 0 while never edited. */
    @ColumnInfo(name = "edit_revision") val editRevision: Int = 0,
    /** E2E edit/delete — the stable E2E identity, null for plain / legacy rows. */
    @ColumnInfo(name = "e2e_message_id") val e2eMessageId: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: Int? = null,
    /** Direct bolt — true only on actual direct delivery. */
    @ColumnInfo(name = "via_direct") val viaDirect: Boolean = false,
)
