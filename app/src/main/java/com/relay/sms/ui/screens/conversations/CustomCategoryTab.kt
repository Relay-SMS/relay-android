/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

/**
 * Round 64 — one tab in the category row for a user-created category.
 * The twin of [CategoryTab] for custom categories: the tab carries the
 * category's id + user-chosen name + colour (not an enum), the unread
 * count of its assigned conversations, and its muted state. Lives in
 * its own file so [CustomCategoryFilter] is not flagged by Detekt's
 * MatchingDeclarationName (the rule counts only this data class
 * there, not the helper functions).
 */
data class CustomCategoryTab(
    val id: Long,
    val name: String,
    val colorArgb: Int?,
    val unreadCount: Int,
    val muted: Boolean,
)
