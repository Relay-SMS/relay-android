/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.categories

/**
 * Round 64 — a user-created category for the conversation list (the
 * domain view of
 * [com.relay.sms.data.local.db.entity.CustomCategoryEntity]).
 *
 * Unlike [MessageCategory] (a fixed enum computed by the classifier),
 * a custom category is user data: the user names it, orders it, and
 * assigns conversations to it by hand. The built-in classifier category
 * is unchanged — a conversation still shows in its classifier tab, and
 * the custom categories are additional tabs it appears in.
 *
 * [colorArgb] is a nullable ARGB int (`null` = no colour, the pill
 * renders without a dot), the same representation as the per-chat
 * bubble colour.
 */
data class CustomCategory(
    val id: Long,
    val name: String,
    val sortOrder: Int,
    val colorArgb: Int? = null,
)
