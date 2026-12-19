/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.GroupReadReceiptStore
import com.relay.sms.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 69 — group read receipts (receive side): a group
 * receipt resolves its group conversation from the packet's
 * group id, stamps `read_at` on the receiver's outgoing
 * messages there, and records the sender's watermark in the
 * per-member store — keyed by the sender, so each member's
 * read state is tracked separately. Nothing else happens: no
 * message, no notification, no notice, no error-log entry.
 * The packet is decoded before the handshake dispatch, so the
 * `0x08` type never reaches the handshake decoder's
 * UNKNOWN_TYPE failure — and it never falls through to the 1:1
 * receipt path either.
 *
 * The stamp itself is [com.relay.sms.data.local.db.dao
 * .MessageDao.markOutgoingReadUpTo]'s contract (first read
 * only, outgoing only, `date <=` the receipt) — the DAO is a
 * Room interface, so the handler test verifies the call, not
 * the SQL.
 */
class E2eHandshakeHandlerGroupReadReceiptTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"
    private val carol = "+33687654321"

    /** In-memory [GroupReadReceiptStore], mirroring the real store's max-keeping contract. */
    private class FakeGroupReadReceiptStore : GroupReadReceiptStore {
        val recorded = mutableMapOf<Long, MutableMap<String, Long>>()
        override val flow: Flow<Map<Long, Map<String, Long>>> =
            MutableStateFlow(emptyMap<Long, Map<String, Long>>())

        override suspend fun record(conversationId: Long, memberAddress: String, readUpToMs: Long) {
            val members = recorded.getOrPut(conversationId) { mutableMapOf() }
            members[memberAddress] = maxOf(members[memberAddress] ?: 0L, readUpToMs)
        }
    }

    private fun groupHarness(
        conversationId: Long? = HANDLER_CONV_ID,
        store: FakeGroupReadReceiptStore = FakeGroupReadReceiptStore(),
        marked: Int = 2,
    ): Pair<E2eHandshakeHandlerHarness, FakeGroupReadReceiptStore> {
        val harness = E2eHandshakeHandlerHarness(groupReadStore = store)
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns conversationId
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns marked
        return harness to store
    }

    private fun groupPacket(readUpToMs: Long): ByteArray =
        GroupReadReceiptPacket.encode(groupIdHex, readUpToMs)

    @Test
    fun `a group receipt marks the group's outgoing messages read and records the member`() = runTest {
        val (harness, store) = groupHarness()
        val readUpToMs = HANDLER_NOW - 60_000L

        val handled = harness.handler.handleDataSms(HANDLER_BOB, groupPacket(readUpToMs), 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, readUpToMs + 999L, HANDLER_NOW)
        }
        assertThat(store.recorded[HANDLER_CONV_ID]).containsExactly(HANDLER_BOB, readUpToMs)
    }

    @Test
    fun `receipts from two members are recorded per member`() = runTest {
        val (harness, store) = groupHarness()
        val bobUpTo = HANDLER_NOW - 60_000L
        val carolUpTo = HANDLER_NOW - 30_000L

        harness.handler.handleDataSms(HANDLER_BOB, groupPacket(bobUpTo), 3, HANDLER_NOW)
        harness.handler.handleDataSms(carol, groupPacket(carolUpTo), 3, HANDLER_NOW)

        coVerify(exactly = 2) {
            harness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, any(), any())
        }
        assertThat(store.recorded[HANDLER_CONV_ID]).containsExactly(
            HANDLER_BOB,
            bobUpTo,
            carol,
            carolUpTo,
        )
    }

    @Test
    fun `a group receipt with no group conversation is handled and marks nothing`() = runTest {
        val (harness, store) = groupHarness(conversationId = null)

        val handled = harness.handler.handleDataSms(HANDLER_BOB, groupPacket(HANDLER_NOW), 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a group receipt from a blocked sender is dropped`() = runTest {
        val store = FakeGroupReadReceiptStore()
        val harness = E2eHandshakeHandlerHarness(
            blocked = setOf(HANDLER_BOB),
            groupReadStore = store,
        )
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(HANDLER_BOB, groupPacket(HANDLER_NOW), 3, HANDLER_NOW)

        assertThat(handled).isFalse()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a group receipt writes nothing to the error log`() = runTest {
        val (harness, _) = groupHarness()

        harness.handler.handleDataSms(HANDLER_BOB, groupPacket(HANDLER_NOW), 3, HANDLER_NOW)

        // A receipt per thread-open must never spam the log.
        io.mockk.verify(exactly = 0) { harness.recorder.recordEvent(any(), any()) }
    }

    @Test
    fun `a group receipt never falls through to the 1-1 path`() = runTest {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val store = FakeGroupReadReceiptStore()
        val harness = E2eHandshakeHandlerHarness(
            conversationRepo = repo,
            groupReadStore = store,
        )
        // The group id resolves to nothing: if the frame fell
        // through to the 1:1 branch, the repo above would hand
        // it a conversation and the stamp would land.
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns null
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns 2

        val handled = harness.handler.handleDataSms(HANDLER_BOB, groupPacket(HANDLER_NOW), 3, HANDLER_NOW)

        assertThat(handled).isTrue()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a 1-1 receipt still routes to the 1-1 path and records no group member`() = runTest {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val store = FakeGroupReadReceiptStore()
        val harness = E2eHandshakeHandlerHarness(
            conversationRepo = repo,
            groupReadStore = store,
        )
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns 2
        val readUpToMs = HANDLER_NOW - 60_000L

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(readUpToMs),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, readUpToMs + 999L, HANDLER_NOW)
        }
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a group receipt still stamps read_at without a store`() = runTest {
        val harness = E2eHandshakeHandlerHarness()
        coEvery {
            harness.groupSessions.conversationIdForGroup(groupIdHex, null)
        } returns HANDLER_CONV_ID
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns 2

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPacket(HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, HANDLER_NOW + 999L, HANDLER_NOW)
        }
    }
}
