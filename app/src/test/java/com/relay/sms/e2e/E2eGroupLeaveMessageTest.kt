/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.invite.InviteFriends
import org.junit.jupiter.api.Test

class E2eGroupLeaveMessageTest {
    private val members = listOf("+15550000001", "+15550000002", "+15550000003")

    @Test fun `leave round trips and rejects hash mismatch`() {
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(
            E2eGroupWireFormat.canonicalMembers(members),
        )
        val encoded = E2eGroupLeaveMessage.encode(
            E2eGroupLeaveMessage.Leave(groupId, members, 123L),
        )
        assertThat(E2eGroupLeaveMessage.decode(encoded)?.groupId).isEqualTo(groupId)
        assertThat(E2eGroupLeaveMessage.decode(encoded.replace(groupId, "0".repeat(32))))
            .isNull()
        assertThat(E2eGroupLeaveMessage.decode("not json")).isNull()
    }

    @Test fun `rejoin round trips and leave decoder rejects it`() {
        val canonical = E2eGroupWireFormat.canonicalMembers(members)
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(canonical)
        val encoded = E2eGroupLeaveMessage.encodeRejoin(
            E2eGroupLeaveMessage.Rejoin(groupId, canonical, canonical.first(), 456L),
        )
        val decoded = E2eGroupLeaveMessage.decodeRejoin(encoded)
        assertThat(decoded?.leaver).isEqualTo(canonical.first())
        assertThat(decoded?.rejoinedAt).isEqualTo(456L)
        // A v2 rejoin must never read as a leave on any build.
        assertThat(E2eGroupLeaveMessage.decode(encoded)).isNull()
        // Leaver outside the member set is rejected.
        val forged = E2eGroupLeaveMessage.encodeRejoin(
            E2eGroupLeaveMessage.Rejoin(groupId, canonical, "+15550000009", 456L),
        )
        assertThat(E2eGroupLeaveMessage.decodeRejoin(forged)).isNull()
    }

    @Test fun `group invite text is exact`() {
        assertThat(InviteFriends.GROUP_MESSAGE).isEqualTo(
            "Would anyone be interested in trying Relay for our group chat? " +
                "It adds end-to-end encryption, HD media sharing, typing indicators, " +
                "read receipts, and more.\n\nhttps://getrelaysms.com/download/",
        )
    }
}
