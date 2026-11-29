/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.Dao
import androidx.room.Query

/**
 * Round 63 — the per-entry pin of a note, split out of [NoteDao]:
 * Detekt caps an interface at 20 functions and [NoteDao] hit the cap
 * when the pin methods landed there. Same table, same repository
 * ([com.relay.sms.data.notes.NoteRepositoryImpl]) — only the
 * interface moved, so the call sites keep their shape.
 */
@Dao
interface NotePinDao {

    /**
     * Round 63 — pins one entry of the note (`messageId = null`, with `pinnedAt = null`,
     * unpins). One pin per note: pinning another entry overwrites the current pin.
     * Mirrors `ConversationDao.setPinnedMessage`.
     */
    @Query(
        "UPDATE notes SET pinned_message_id = :messageId, " +
            "pinned_message_at = :pinnedAt WHERE id = :id",
    )
    suspend fun setPinnedMessage(id: Long, messageId: Long?, pinnedAt: Long?)

    /**
     * Round 63 — clears the pin when the pinned entry is deleted. The targeted UPDATE
     * touches only the note whose pin points at this entry; called by the repository's
     * delete path. Mirrors `ConversationDao.clearPinnedMessageIfMessage`.
     */
    @Query(
        "UPDATE notes SET pinned_message_id = NULL, pinned_message_at = NULL " +
            "WHERE pinned_message_id = :messageId",
    )
    suspend fun clearPinnedMessageIfMessage(messageId: Long)
}
