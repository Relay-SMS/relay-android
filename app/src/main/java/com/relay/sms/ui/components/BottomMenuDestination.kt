/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

/**
 * Round 64 — the bottom menu's two destinations (Messages left,
 * Vault right). Lives in its own file so [RelayBottomMenu] is not
 * flagged by Detekt's MatchingDeclarationName (the rule counts only
 * the enum here, not the composable).
 */
enum class BottomMenuDestination {
    MESSAGES,
    VAULT,
}
