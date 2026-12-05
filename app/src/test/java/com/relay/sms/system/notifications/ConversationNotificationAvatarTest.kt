/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Conversation-notification avatar decisions that are pure enough
 * for plain JVM: the shortcut id carries no address, a real name
 * supplies initials, and a bare number falls back to the
 * unknown-person disc. Bitmap rendering itself is Android-only and
 * fail-soft here (the stubs throw, the helper returns null).
 */
class ConversationNotificationAvatarTest {

    @Test fun `shortcut id is stable and carries no address`() {
        assertEquals("conversation-42", conversationShortcutId(42L))
        assertFalse(conversationShortcutId(42L).contains("+"))
    }

    @Test fun `a real name supplies initials`() {
        assertTrue(notificationAvatarHasInitials("Marie Tellstock"))
        assertEquals("MT", notificationAvatarInitials("Marie Tellstock"))
        assertEquals("M", notificationAvatarInitials("Marie"))
    }

    @Test fun `a bare number gets the unknown disc`() {
        assertFalse(notificationAvatarHasInitials("+1 555 123 4567"))
        assertNull(notificationAvatarInitials("+1 555 123 4567"))
        assertNull(notificationAvatarInitials("40404"))
        assertNull(notificationAvatarInitials(""))
    }

    @Test fun `rendering is fail-soft on plain JVM`() {
        // Bitmap creation throws Stub! here; the helper must return
        // null so the notification posts without an icon instead of
        // failing.
        assertNull(renderNotificationAvatar(null, "Marie"))
        assertNull(renderGroupNotificationAvatar(emptyList()))
    }

    @Test fun `decoding garbage bytes is fail-soft`() {
        assertNull(decodeNotificationAvatarBytes(byteArrayOf(1, 2, 3), 192))
    }
}
