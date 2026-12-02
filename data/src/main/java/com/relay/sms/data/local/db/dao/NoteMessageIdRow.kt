/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.ColumnInfo

/**
 * One row of [NoteMessageDao.observeEntryIds]: the hub's
 * entry-deletion collector watches every entry's id (and its
 * note) and pushes `note_message_deleted` for an id that
 * disappears while its note still exists.
 */
data class NoteMessageIdRow(
    val id: Long,
    @ColumnInfo(name = "note_id") val noteId: Long,
)
