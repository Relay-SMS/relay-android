/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.ColumnInfo

/**
 * One incoming encrypted chunk row for the automatic chunk-recovery
 * scan. [fileName] is the effective chunk wire name: on the hub the
 * stored attachment name is only `relay-media-<fileId>.bin`, so the
 * DAO resolves the original chunk name from the media-key row; on a
 * linked device the synced attachment already carries the chunk
 * name. Rows whose key has not arrived cannot be classified as a
 * chunk and are not returned.
 */
data class ChunkRecoveryCandidate(
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    @ColumnInfo(name = "address") val address: String,
    @ColumnInfo(name = "date") val date: Long,
    @ColumnInfo(name = "sub_id") val subId: Int?,
    @ColumnInfo(name = "file_name") val fileName: String?,
)
