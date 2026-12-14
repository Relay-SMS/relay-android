/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

/** One thing a user can try to do with a category. */
enum class CategoryAction {
    /** Assign, create, rename, recolour, reorder, edit or delete. */
    ORGANIZE,

    /** View and select a category tab. */
    SELECT_TAB,

    /** The Settings master toggle: all smart filters on or off. */
    TOGGLE_SHOW_CATEGORIES,

    /** Mute or unmute a category's notifications. */
    MUTE,

    /** Mark every conversation in a category as read. */
    MARK_ALL_READ,

    /** Delete every message in a category (the category stays). */
    DELETE_ALL_MESSAGES,

    /** The OTP verification-code retention (privacy deletion). */
    SET_OTP_RETENTION,

    /** Delete-after-24-hours on or off (grandfathered, see below). */
    TOGGLE_AUTO_DELETE_24H,

    /** Create, edit or toggle a custom filter rule. */
    AUTHOR_CUSTOM_FILTER,

    /** Delete a custom filter rule. */
    DELETE_CUSTOM_FILTER,
}

/**
 * Kristin, 2026-12-14 — organizing categories is Relay Pro, for
 * built-in and custom categories alike. The built-in smart
 * filtering itself stays Free: the tabs show, file conversations
 * and can be selected, and the Settings "Show categories" master
 * toggle turns ALL of them on or off together. What Free cannot
 * do is organize: assign a conversation or note to a category,
 * create, rename, recolour, reorder or delete a category, or edit
 * a category's include / exclude chats, only-unread or
 * include-muted options. Existing organization is never deleted
 * or reset on a downgrade — it stays visible and effective, just
 * not editable until Pro returns.
 *
 * The actions that were already Free stay Free on every category,
 * built-in or custom: mute, mark all as read, delete all
 * messages, and the OTP verification-code retention (a privacy
 * deletion setting, not organizing). Delete-after-24-hours keeps
 * its grandfather rule: Pro to enable, already-enabled keeps
 * running and can always be turned off. Custom filter rules keep
 * theirs: Pro to create / edit / toggle, delete always Free.
 */
object CategoryOrganizationPolicy {

    /**
     * Whether [action] is allowed. [autoDeleteCurrentlyEnabled]
     * only matters for [CategoryAction.TOGGLE_AUTO_DELETE_24H]:
     * turning an already-enabled auto-delete off is always
     * allowed, enabling it needs Pro.
     */
    fun canUse(
        action: CategoryAction,
        isPro: Boolean,
        autoDeleteCurrentlyEnabled: Boolean = false,
    ): Boolean = when (action) {
        CategoryAction.ORGANIZE,
        CategoryAction.AUTHOR_CUSTOM_FILTER,
        -> isPro
        CategoryAction.TOGGLE_AUTO_DELETE_24H ->
            isPro || autoDeleteCurrentlyEnabled
        CategoryAction.SELECT_TAB,
        CategoryAction.TOGGLE_SHOW_CATEGORIES,
        CategoryAction.MUTE,
        CategoryAction.MARK_ALL_READ,
        CategoryAction.DELETE_ALL_MESSAGES,
        CategoryAction.SET_OTP_RETENTION,
        CategoryAction.DELETE_CUSTOM_FILTER,
        -> true
    }

    /** Shorthand for the organizing gate every edit path checks. */
    fun canOrganize(isPro: Boolean): Boolean =
        canUse(CategoryAction.ORGANIZE, isPro)
}
