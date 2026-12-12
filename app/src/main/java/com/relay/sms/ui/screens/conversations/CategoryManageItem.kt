/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.annotation.StringRes
import com.relay.sms.domain.categories.MessageCategory

/**
 * Round 67 — one box on the Categories management screen: a built-in
 * filter category or a user-created one, in the user's order (see
 * [mergeCategoryOrder]).
 *
 * [builtin] is the enum for a built-in, null for a custom category.
 * [name] is the name to show for a custom category, or the rename
 * override for a built-in (null = the default label from the
 * strings). [descriptionRes] is the sub-text saying what a RENAMED
 * built-in does (null for customs and for unrenamed built-ins).
 * [colorArgb] is the category colour, or null for the theme colours.
 * [muted] / [autoDeleteEnabled] are the live toggle states of the
 * box's own options. [isOtp] marks the OTP built-in, whose box
 * carries the verification-code retention instead of the
 * delete-after-24h option. [canDelete] is false for built-ins — they
 * can be renamed and reordered, never deleted.
 */
data class CategoryManageItem(
    val key: CategoryManageKey,
    val builtin: MessageCategory?,
    val name: String?,
    @StringRes val descriptionRes: Int?,
    val colorArgb: Int?,
    val muted: Boolean,
    val autoDeleteEnabled: Boolean,
    val isOtp: Boolean,
    val canDelete: Boolean,
    /** Categories overhaul — the view shows only unread chats. */
    val onlyUnread: Boolean = false,
    /** Categories overhaul — muted chats show in the view. */
    val includeMuted: Boolean = true,
    /** Categories overhaul — chats explicitly kept out. */
    val excludedConversationIds: Set<Long> = emptySet(),
)
