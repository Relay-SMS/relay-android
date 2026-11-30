/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.GroupNameStore
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — group name sync (receive side): a group-name
 * packet resolves its group conversation from the packet's
 * group id and applies the rename to the conversation's
 * `customName` — but only when the rename wins
 * last-writer-wins against the stored record, so a delayed
 * older packet never rewinds a newer name. Nothing else
 * happens: no message, no notification, no notice, no
 * error-log entry. The packet is decoded before the handshake
 * dispatch, so the `0x0B` type never reaches the handshake
 * decoder's UNKNOWN_TYPE failure.
 *
 * The conversation-row write is what linked devices see (the
 * sync engine pushes the updated conversation with the new
 * `custom_name`), so the handler forwards nothing itself —
 * the test verifies the row write, not the sync.
 */
class E2eHandshakeHandlerGroupNameTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"
    private val carol = "+33687654321"

    /** In-memory [GroupNameStore], mirroring the real store's last-writer-wins contract. */
    private class FakeGroupNameStore : GroupNameStore {
        val records = mutableMapOf<String, GroupNameStore.Record>()
        override val flow: Flow<Map<String, GroupNameStore.Record>> =
            MutableStateFlow(emptyMap<String, GroupNameStore.Record>())

        override suspend fun applyIfNewer(
            groupIdHex: String,
            name: String?,
            updatedAtMs: Long,
            senderAddress: String,
        ): Boolean {
            val sender = senderAddress.canonicalPhone()
            val existing = records[groupIdHex]
            val won = existing == null ||
                updatedAtMs > existing.updatedAtMs ||
                (updatedAtMs == existing.updatedAtMs && sender > existing.senderAddress)
            if (won) records[groupIdHex] = GroupNameStore.Record(name, updatedAtMs, sender)
            return won
        }
    }

    private fun groupHarness(
        conversationId: Long? = HANDLER_CONV_ID,
        store: FakeGroupNameStore = FakeGroupNameStore(),
        blocked: Set<String> = emptySet(),
    ): Pair<E2eHandshakeHandlerHarness, FakeGroupNameStore> {
        val harness = E2eHandshakeHandlerHarness(groupNameStore = store, blocked = blocked)
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns conversationId
        coEvery { harness.conversationDao.setCustomName(any(), any()) } just Runs
        return harness to store
    }

    private fun groupPacket(name: String?, updatedAtMs: Long): ByteArray =
        GroupNamePacket.encode(groupIdHex, name, updatedAtMs)

    @Test
    fun `a group name packet renames the group conversation and records the win`() = runTest {
        val (harness, store) = groupHarness()

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket("Family", HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.conversationDao.setCustomName(HANDLER_CONV_ID, "Family")
        }
        assertThat(store.records[groupIdHex]).isEqualTo(
            GroupNameStore.Record("Family", HANDLER_NOW, HANDLER_BOB),
        )
    }

    @Test
    fun `a delayed older rename does not rewind a newer name`() = runTest {
        val (harness, store) = groupHarness()

        harness.handler.handleDataSms(HANDLER_BOB, groupPacket("New", HANDLER_NOW), 3, HANDLER_NOW)
        harness.handler.handleDataSms(carol, groupPacket("Stale", HANDLER_NOW - 60_000L), 3, HANDLER_NOW)

        coVerify(exactly = 1) {
            harness.conversationDao.setCustomName(HANDLER_CONV_ID, "New")
        }
        assertThat(store.records[groupIdHex]?.name).isEqualTo("New")
    }

    @Test
    fun `an equal-timestamp tie goes to the greater sender`() = runTest {
        val (harness, store) = groupHarness()

        harness.handler.handleDataSms(HANDLER_BOB, groupPacket("Bob", HANDLER_NOW), 3, HANDLER_NOW)
        harness.handler.handleDataSms(carol, groupPacket("Carol", HANDLER_NOW), 3, HANDLER_NOW)

        coVerify(exactly = 1) {
            harness.conversationDao.setCustomName(HANDLER_CONV_ID, "Carol")
        }
        assertThat(store.records[groupIdHex]?.name).isEqualTo("Carol")
    }

    @Test
    fun `a cleared name applies a null custom name`() = runTest {
        val (harness, store) = groupHarness()

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket(null, HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.conversationDao.setCustomName(HANDLER_CONV_ID, null)
        }
        assertThat(store.records[groupIdHex]?.name).isNull()
    }

    @Test
    fun `a group name packet with no group conversation is handled and renames nothing`() = runTest {
        val (harness, store) = groupHarness(conversationId = null)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket("Family", HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 0) { harness.conversationDao.setCustomName(any(), any()) }
        assertThat(store.records).isEmpty()
    }

    @Test
    fun `a group name packet from a blocked sender is dropped`() = runTest {
        val (harness, store) = groupHarness(blocked = setOf(HANDLER_BOB))

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket("Family", HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isFalse()
        coVerify(exactly = 0) { harness.conversationDao.setCustomName(any(), any()) }
        assertThat(store.records).isEmpty()
    }

    @Test
    fun `a group name packet without a store still renames`() = runTest {
        val harness = E2eHandshakeHandlerHarness()
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns HANDLER_CONV_ID
        coEvery { harness.conversationDao.setCustomName(any(), any()) } just Runs

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket("Family", HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.conversationDao.setCustomName(HANDLER_CONV_ID, "Family")
        }
    }
}
