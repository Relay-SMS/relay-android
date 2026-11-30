/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — the group rename path of the E2E sync glue:
 * `rename_conversation` becomes the phone's own rename
 * (normalized, stored, broadcast as the 0x0B group-name
 * packet), group-only. Split from RepositoryE2eSyncSourceTest
 * the way the send paths were — the harness lives in
 * RepositoryE2eSyncSourceHarness.
 */
class RepositoryE2eSyncSourceRenameTest {

    private fun groupConversation(harness: RepositoryE2eSyncSourceHarness) {
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, "$ALICE,$BOB")
    }

    @Test fun `renameGroup renames a group conversation through the use case`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupConversation(harness)
        coEvery { harness.toggleConvState.rename(CONVERSATION_ID, "Family") } just Runs

        val applied = harness.source.renameGroup(CONVERSATION_ID, "Family")

        assertThat(applied).isTrue()
        coVerify(exactly = 1) { harness.toggleConvState.rename(CONVERSATION_ID, "Family") }
    }

    @Test fun `renameGroup clears the name with a null`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        groupConversation(harness)
        coEvery { harness.toggleConvState.rename(CONVERSATION_ID, null) } just Runs

        val applied = harness.source.renameGroup(CONVERSATION_ID, null)

        assertThat(applied).isTrue()
        coVerify(exactly = 1) { harness.toggleConvState.rename(CONVERSATION_ID, null) }
    }

    @Test fun `renameGroup drops for a 1-1 conversation`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
            conversation(CONVERSATION_ID, ALICE)

        val applied = harness.source.renameGroup(CONVERSATION_ID, "Family")

        assertThat(applied).isFalse()
        coVerify(exactly = 0) { harness.toggleConvState.rename(any(), any()) }
    }

    @Test fun `renameGroup drops when the conversation is unknown`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findById(CONVERSATION_ID) } returns null

        val applied = harness.source.renameGroup(CONVERSATION_ID, "Family")

        assertThat(applied).isFalse()
        coVerify(exactly = 0) { harness.toggleConvState.rename(any(), any()) }
    }
}
