/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Round 64 — the many-to-many assignment of a conversation to a custom
 * category (see [CustomCategoryEntity]).
 *
 * A conversation can sit in several custom categories at once (Kristin:
 * "assign it to categories", plural), and a category holds any number of
 * conversations. Both foreign keys cascade: deleting a conversation
 * drops its assignments, and deleting a category unassigns its
 * conversations — a category delete never deletes a conversation.
 */
@Entity(
    tableName = "conversation_category_cross_ref",
    primaryKeys = ["conversation_id", "custom_category_id"],
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = CustomCategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["custom_category_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["custom_category_id"]),
    ],
)
data class ConversationCategoryCrossRef(
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    @ColumnInfo(name = "custom_category_id") val customCategoryId: Long,
)
