/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.notification

/**
 * Removes a conversation's system-visible notification shortcut
 * (label + avatar in the launcher / sharesheet). The shortcut is
 * published when a message notification posts, so a conversation
 * that enters the vault — or is deleted — must have it removed at
 * that moment, not whenever the next message happens to arrive.
 * The implementation lives in `:app`; domain only names the need.
 */
interface ConversationShortcutRemover {
    fun removeConversationShortcut(conversationId: Long)
}

/** Default for tests and constructions without the app binding. */
object NoOpConversationShortcutRemover : ConversationShortcutRemover {
    override fun removeConversationShortcut(conversationId: Long) = Unit
}
