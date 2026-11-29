/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Round 64 — a user-created category for the conversation list.
 *
 * Unlike the built-in [com.relay.sms.domain.categories.MessageCategory]
 * enum (computed by the classifier from the latest message), a custom
 * category is user data: the user names it, orders it, and assigns
 * conversations to it by hand. It is stored, not computed — hence a
 * table, plus the [ConversationCategoryCrossRef] join table for the
 * many-to-many assignment (a conversation can sit in several custom
 * categories at once).
 *
 * The colour is a nullable ARGB int, the same representation as
 * `ConversationEntity.bubbleColorArgb`: `null` = no colour (the pill
 * renders without a dot). The colour choices come from the same closed
 * palette ([com.relay.sms.ui.theme.BubbleColorPalette]) — a free picker
 * is deliberately not offered, so the dot stays readable in both themes.
 */
@Entity(
    tableName = "custom_categories",
    indices = [
        Index(value = ["sort_order"]),
    ],
)
data class CustomCategoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "name") val name: String,
    /** Position in the user's order, as shown in the tab row and the management screen. */
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    /** Nullable ARGB colour for the pill dot; null = no colour. */
    @ColumnInfo(name = "color_argb") val colorArgb: Int? = null,
)
