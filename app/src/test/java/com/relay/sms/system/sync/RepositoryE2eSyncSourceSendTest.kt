/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.PlainReason
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 69 + 70 — the send paths of the E2E sync glue: `send_read_receipt`
 * (0x07) and `send_typing` (0x04 / 0x05). Split from
 * RepositoryE2eSyncSourceTest when that class passed Detekt's LargeClass
 * limit; the harness lives in RepositoryE2eSyncSourceHarness.
 */
class RepositoryE2eSyncSourceSendTest {

    private val bottomSignal = PresenceSignal(PresenceState.ViewingBottom)
    private val awaySignal = PresenceSignal(PresenceState.Away)

    @Test fun `sendReadReceipt sends the 0x07 receipt for a 1-1 encrypted peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true, defaultSubId = 3)
        every { harness.receipts.sendReadReceipt(ALICE, 3, NOW) } returns true

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isTrue()
        verify(exactly = 1) { harness.receipts.sendReadReceipt(ALICE, 3, NOW) }
    }

    @Test fun `sendReadReceipt drops when the read-receipts toggle is off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(false)

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.receipts.sendReadReceipt(any(), any(), any()) }
    }

    @Test fun `sendReadReceipt drops for a group conversation`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, "$ALICE,$BOB")

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.receipts.sendReadReceipt(any(), any(), any()) }
        // The cheap refusal runs before any settings read.
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendReadReceipt drops when the conversation is unknown`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns null

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.receipts.sendReadReceipt(any(), any(), any()) }
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendReadReceipt drops when the peer has no live session`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness, state = E2ePeerState.PROBING)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true)

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.receipts.sendReadReceipt(any(), any(), any()) }
    }

    @Test fun `sendReadReceipt answers false when the radio refuses`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true, defaultSubId = 3)
        every { harness.receipts.sendReadReceipt(ALICE, 3, NOW) } returns false

        val sent = harness.source.sendReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        verify(exactly = 1) { harness.receipts.sendReadReceipt(ALICE, 3, NOW) }
    }

    @Test fun `sendGroupReadReceipt sends the 0x08 group frame for an encrypted group`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true, defaultSubId = 3)
        coEvery { harness.receipts.sendGroupReadReceipt(listOf(ALICE, BOB), 3, NOW) } returns true

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isTrue()
        coVerify(exactly = 1) {
            harness.receipts.sendGroupReadReceipt(listOf(ALICE, BOB), 3, NOW)
        }
        verify(exactly = 0) { harness.receipts.sendReadReceipt(any(), any(), any()) }
    }

    @Test fun `sendGroupReadReceipt drops when the read-receipts toggle is off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(false)

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.receipts.sendGroupReadReceipt(any(), any(), any()) }
    }

    @Test fun `sendGroupReadReceipt drops for a 1-1 conversation`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.receipts.sendGroupReadReceipt(any(), any(), any()) }
        // The cheap refusal runs before any settings read.
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendGroupReadReceipt drops for a group that is not encrypted`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, "$ALICE,$BOB")
        coEvery { harness.groupStates.groupState(listOf(ALICE, BOB)) } returns
            GroupEncryptionState.Plain(
                PlainReason.MEMBER_NOT_RELAY,
                listOf(BOB),
            )
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true)

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.receipts.sendGroupReadReceipt(any(), any(), any()) }
    }

    @Test fun `sendGroupReadReceipt drops when the conversation is unknown`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns null

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.receipts.sendGroupReadReceipt(any(), any(), any()) }
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendGroupReadReceipt answers false when the radio refuses`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWith(true, defaultSubId = 3)
        coEvery { harness.receipts.sendGroupReadReceipt(listOf(ALICE, BOB), 3, NOW) } returns false

        val sent = harness.source.sendGroupReadReceipt(CONVERSATION_ID, NOW)

        assertThat(sent).isFalse()
        coVerify(exactly = 1) {
            harness.receipts.sendGroupReadReceipt(listOf(ALICE, BOB), 3, NOW)
        }
    }

    @Test fun `sendTyping sends the 0x04 packet for a 1-1 encrypted peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithTyping(true, defaultSubId = 3)
        every { harness.typing.sendTyping(ALICE, 3, true) } returns true

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isTrue()
        verify(exactly = 1) { harness.typing.sendTyping(ALICE, 3, true) }
    }

    @Test fun `sendTyping sends the STOP packet for a 1-1 encrypted peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithTyping(true, defaultSubId = 3)
        every { harness.typing.sendTyping(ALICE, 3, false) } returns true

        val sent = harness.source.sendTyping(CONVERSATION_ID, false)

        assertThat(sent).isTrue()
        verify(exactly = 1) { harness.typing.sendTyping(ALICE, 3, false) }
    }

    @Test fun `sendTyping drops when the typing toggle is off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithTyping(false)

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.typing.sendTyping(any(), any(), any()) }
        coVerify(exactly = 0) { harness.typing.sendGroupTyping(any(), any(), any()) }
    }

    @Test fun `sendTyping drops when the peer has no live session`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness, state = E2ePeerState.PROBING)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithTyping(true)

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.typing.sendTyping(any(), any(), any()) }
        // The cheap refusal runs before any settings read.
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendTyping drops when the conversation is unknown`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns null

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.typing.sendTyping(any(), any(), any()) }
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendTyping sends the 0x05 group packet for an encrypted group`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithTyping(true, defaultSubId = 3)
        coEvery { harness.typing.sendGroupTyping(listOf(ALICE, BOB), 3, true) } returns true

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isTrue()
        coVerify(exactly = 1) {
            harness.typing.sendGroupTyping(listOf(ALICE, BOB), 3, true)
        }
        verify(exactly = 0) { harness.typing.sendTyping(any(), any(), any()) }
    }

    @Test fun `sendTyping sends the group STOP packet too`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithTyping(true, defaultSubId = 3)
        coEvery { harness.typing.sendGroupTyping(listOf(ALICE, BOB), 3, false) } returns true

        val sent = harness.source.sendTyping(CONVERSATION_ID, false)

        assertThat(sent).isTrue()
        coVerify(exactly = 1) {
            harness.typing.sendGroupTyping(listOf(ALICE, BOB), 3, false)
        }
    }

    @Test fun `sendTyping drops for a group that is not encrypted`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, "$ALICE,$BOB")
        coEvery { harness.groupStates.groupState(listOf(ALICE, BOB)) } returns
            GroupEncryptionState.Plain(
                PlainReason.MEMBER_NOT_RELAY,
                listOf(BOB),
            )
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithTyping(true)

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.typing.sendGroupTyping(any(), any(), any()) }
        verify(exactly = 0) { harness.typing.sendTyping(any(), any(), any()) }
    }

    @Test fun `sendTyping answers false when the radio refuses`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithTyping(true, defaultSubId = 3)
        every { harness.typing.sendTyping(ALICE, 3, true) } returns false

        val sent = harness.source.sendTyping(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 1) { harness.typing.sendTyping(ALICE, 3, true) }
    }

    // -- Round 72: send_presence --------------------------------------

    @Test fun `sendPresence sends the 0x06 packet for a 1-1 encrypted peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        every {
            harness.presence.sendPresence(ALICE, 3, bottomSignal, linkedOrigin = true)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isTrue()
        verify(exactly = 1) {
            harness.presence.sendPresence(ALICE, 3, bottomSignal, linkedOrigin = true)
        }
    }

    @Test fun `sendPresence sends the STOP packet for a 1-1 encrypted peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        every {
            harness.presence.sendPresence(ALICE, 3, awaySignal, linkedOrigin = true, stopGrace = true)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, false)

        assertThat(sent).isTrue()
        verify(exactly = 1) {
            harness.presence.sendPresence(
                ALICE,
                3,
                awaySignal,
                linkedOrigin = true,
                stopGrace = true,
            )
        }
    }

    // -- Round 73: send_presence records the view ---------------------

    @Test fun `sendPresence VIEWING records the view for the boot answer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        every {
            harness.presence.sendPresence(ALICE, 3, bottomSignal, linkedOrigin = true)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isTrue()
        coVerify(exactly = 1) { harness.lastViewed.record(CONVERSATION_ID, any()) }
    }

    @Test fun `sendPresence STOP records nothing`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        every {
            harness.presence.sendPresence(ALICE, 3, awaySignal, linkedOrigin = true, stopGrace = true)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, false)

        assertThat(sent).isTrue()
        coVerify(exactly = 0) { harness.lastViewed.record(any(), any()) }
    }

    @Test fun `sendPresence drops when the presence toggle is off`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithPresence(false)

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.presence.sendPresence(any(), any(), any<PresenceSignal>(), any(), any()) }
    }

    @Test fun `sendPresence drops when the peer has no live session`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness, state = E2ePeerState.PROBING)
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithPresence(true)

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.presence.sendPresence(any(), any(), any<PresenceSignal>(), any(), any()) }
        // The cheap refusal runs before any settings read.
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendPresence drops when the conversation is unknown`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns null

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        verify(exactly = 0) { harness.presence.sendPresence(any(), any(), any<PresenceSignal>(), any(), any()) }
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendPresence sends the 0x0C group packet for an encrypted group`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        coEvery {
            harness.presence.sendGroupPresence(listOf(ALICE, BOB), 3, bottomSignal, linkedOrigin = true)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isTrue()
        coVerify(exactly = 1) {
            harness.presence.sendGroupPresence(
                listOf(ALICE, BOB),
                3,
                bottomSignal,
                linkedOrigin = true,
            )
        }
        verify(exactly = 0) { harness.presence.sendPresence(any(), any(), any<PresenceSignal>(), any(), any()) }
    }

    @Test fun `sendPresence sends the group STOP packet too`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        // Linked group STOPs ride the flap grace at the hub
        // (2026-12-18), they are scheduled, not sent at once.
        every {
            harness.presence.scheduleLinkedGroupPresenceStop(listOf(ALICE, BOB), 3, awaySignal)
        } returns true

        val sent = harness.source.sendPresence(CONVERSATION_ID, false)

        assertThat(sent).isTrue()
        verify(exactly = 1) {
            harness.presence.scheduleLinkedGroupPresenceStop(listOf(ALICE, BOB), 3, awaySignal)
        }
    }

    @Test fun `sendPresence drops for a group that is not encrypted`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, "$ALICE,$BOB")
        coEvery { harness.groupStates.groupState(listOf(ALICE, BOB)) } returns
            GroupEncryptionState.Plain(
                PlainReason.MEMBER_NOT_RELAY,
                listOf(BOB),
            )
        coEvery { harness.settings.hydratedOrNull() } returns settingsWithPresence(true)

        val sent = harness.source.sendPresence(CONVERSATION_ID, true)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.presence.sendGroupPresence(any(), any(), any<PresenceSignal>(), any()) }
        verify(exactly = 0) { harness.presence.sendPresence(any(), any(), any<PresenceSignal>(), any(), any()) }
        // The cheap refusal runs before any settings read.
        coVerify(exactly = 0) { harness.settings.hydratedOrNull() }
    }

    @Test fun `sendPresence answers false when the radio refuses`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        oneToOneEncrypted(harness)
        coEvery { harness.settings.hydratedOrNull() } returns
            settingsWithPresence(true, defaultSubId = 3)
        every {
            harness.presence.sendPresence(ALICE, 3, awaySignal, linkedOrigin = true, stopGrace = true)
        } returns false

        val sent = harness.source.sendPresence(CONVERSATION_ID, false)

        assertThat(sent).isFalse()
        verify(exactly = 1) {
            harness.presence.sendPresence(
                ALICE,
                3,
                awaySignal,
                linkedOrigin = true,
                stopGrace = true,
            )
        }
    }
}
