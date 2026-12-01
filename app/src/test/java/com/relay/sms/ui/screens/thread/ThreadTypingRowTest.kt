/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 72 — the group typing avatars never showed: the row
 * checked `isPeerTyping` first, and that flag is true for a group
 * too (the manager derives the typing conversation set from the
 * same store as the sender map), so the bare 1:1 bubble always
 * won and the avatar branch was unreachable. [typingRowStyle]
 * must prefer avatars whenever any resolved, so one typer shows
 * a single avatar and two typers show the overlapping stack.
 */
class ThreadTypingRowTest {

    @Test fun `group typer shows avatars even though isPeerTyping is true`() {
        assertThat(typingRowStyle(isPeerTyping = true, avatarCount = 1))
            .isEqualTo(TypingRowStyle.AVATARS)
    }

    @Test fun `two group typers show avatars even though isPeerTyping is true`() {
        assertThat(typingRowStyle(isPeerTyping = true, avatarCount = 2))
            .isEqualTo(TypingRowStyle.AVATARS)
    }

    @Test fun `one to one typing shows the bare bubble`() {
        assertThat(typingRowStyle(isPeerTyping = true, avatarCount = 0))
            .isEqualTo(TypingRowStyle.BARE_BUBBLE)
    }

    @Test fun `nobody typing renders nothing`() {
        assertThat(typingRowStyle(isPeerTyping = false, avatarCount = 0))
            .isEqualTo(TypingRowStyle.NONE)
    }

    @Test fun `avatars win without isPeerTyping too`() {
        assertThat(typingRowStyle(isPeerTyping = false, avatarCount = 1))
            .isEqualTo(TypingRowStyle.AVATARS)
    }
}
