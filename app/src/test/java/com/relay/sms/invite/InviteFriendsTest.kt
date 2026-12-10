/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.invite

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class InviteFriendsTest {

    @Test fun `group invite stages alone in an empty draft`() {
        assertThat(InviteFriends.appendGroupInviteToDraft(""))
            .isEqualTo(InviteFriends.GROUP_MESSAGE)
        assertThat(InviteFriends.appendGroupInviteToDraft("  "))
            .isEqualTo(InviteFriends.GROUP_MESSAGE)
    }

    @Test fun `group invite keeps an existing draft above it`() {
        assertThat(InviteFriends.appendGroupInviteToDraft("Hi all  "))
            .isEqualTo("Hi all\n\n${InviteFriends.GROUP_MESSAGE}")
    }

    @Test fun `group invite does not duplicate on a second tap`() {
        val staged = InviteFriends.appendGroupInviteToDraft("Hi all")
        assertThat(InviteFriends.appendGroupInviteToDraft(staged)).isEqualTo(staged)
    }
}
