/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

/**
 * Round 64 — the bottom menu's destinations (Messages left, Vault
 * right). Lives in its own file so [RelayBottomMenu] is not
 * flagged by Detekt's MatchingDeclarationName (the rule counts only
 * the enum here, not the composable).
 *
 * Round 71 — [SCHEDULED] joins them, rightmost: "Scheduled
 * messages" moved out of the conversation-list overflow menu into
 * the bottom menu, showing only while a scheduled message exists.
 *
 * Round 72 — the content gates are gone (see
 * [com.relay.sms.ui.components.bottomMenuDestinations]): Messages,
 * Vault and Scheduled are peers in the bottom-menu scaffold, and
 * tapping one switches tabs. Kristin 2026-12-13 — Vault and
 * Scheduled are opt-in tabs (Appearance toggles, off by
 * default); Messages always renders.
 */
enum class BottomMenuDestination {
    MESSAGES,
    VAULT,
    SCHEDULED,
}
