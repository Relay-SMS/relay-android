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
 * Round 67 — one row of a conversation's EXPLICIT assignment to a
 * built-in filter category (see
 * [com.relay.sms.domain.categories.MessageCategory]).
 *
 * The twin of [ConversationCategoryCrossRef] for the built-ins: the
 * custom cross-ref cannot hold them (its foreign key points at
 * `custom_categories`). The column stores the enum NAME — never
 * rename an entry (see [com.relay.sms.domain.categories
 * .MessageCategory]); an unknown name is dropped at read time.
 *
 * The mere PRESENCE of rows for a conversation — here or in the
 * custom cross-ref — is the explicit assignment: the conversation
 * then shows ONLY in its explicitly assigned categories, and the
 * classifier-derived category is ignored. With no rows in either
 * table, the conversation shows in its classifier category as
 * before. Deleting a conversation drops its rows (CASCADE); there
 * is no category row to cascade from, the built-ins are an enum.
 */
@Entity(
    tableName = "conversation_builtin_category_cross_ref",
    primaryKeys = ["conversation_id", "builtin_category"],
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["builtin_category"]),
    ],
)
data class ConversationBuiltinCategoryCrossRef(
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    /** The [com.relay.sms.domain.categories.MessageCategory] name. */
    @ColumnInfo(name = "builtin_category") val builtinCategory: String,
)
