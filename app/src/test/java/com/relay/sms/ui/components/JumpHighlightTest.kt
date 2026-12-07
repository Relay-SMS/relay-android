/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The jump ring / pinned flag match ([messageOrLeaderMatchesTarget]):
 * a null target matches nothing. Regression pin for Kristin
 * 2026-12-06 — every incoming group bubble wore the blue jump ring
 * because the nullable leader id (null on ordinary messages) was
 * compared directly against the nullable jump id, and
 * `null == null` highlighted the whole thread.
 */
class JumpHighlightTest {

    @Test
    fun `no jump target rings no ordinary message`() {
        assertThat(
            messageOrLeaderMatchesTarget(
                messageId = 42L,
                leaderMessageId = null,
                targetId = null,
            ),
        ).isFalse()
    }

    @Test
    fun `no jump target rings no transfer leader`() {
        assertThat(
            messageOrLeaderMatchesTarget(
                messageId = 42L,
                leaderMessageId = 7L,
                targetId = null,
            ),
        ).isFalse()
    }

    @Test
    fun `jump target rings the named message`() {
        assertThat(
            messageOrLeaderMatchesTarget(
                messageId = 42L,
                leaderMessageId = null,
                targetId = 42L,
            ),
        ).isTrue()
    }

    @Test
    fun `jump target rings the transfer through its leader`() {
        assertThat(
            messageOrLeaderMatchesTarget(
                messageId = 42L,
                leaderMessageId = 7L,
                targetId = 7L,
            ),
        ).isTrue()
    }

    @Test
    fun `jump target rings no other message`() {
        assertThat(
            messageOrLeaderMatchesTarget(
                messageId = 42L,
                leaderMessageId = 7L,
                targetId = 99L,
            ),
        ).isFalse()
    }
}
