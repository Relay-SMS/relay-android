/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.GroupPresenceLastSeenStore
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Last-seen on receipt (see [PresenceManager.onMessageReceived] /
 * [PresenceManager.onGroupMessageReceived]): a message from a peer
 * stamps their last-seen with the message's own time — the peer was
 * clearly active when they sent it — instead of waiting for their
 * next presence packet. The stamp is forward-only (a delayed or
 * re-fed message never regresses a newer value), clamped to the
 * receipt time (a peer cannot have been seen in the future), and
 * never marks the peer active (sending proves activity at send
 * time, not that they are viewing the thread now). 1:1 persists
 * through its store; group persists per member through the
 * group store, like group presence.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class PresenceManagerMessageReceivedTest {

    private class FakePresenceLastSeenStore(
        initial: Map<Long, Long> = emptyMap(),
    ) : PresenceLastSeenStore {
        override val flow: Flow<Map<Long, Long>> = flowOf(initial)
        val recorded = mutableListOf<Pair<Long, Long>>()
        override suspend fun record(conversationId: Long, seenAtMs: Long) {
            recorded += conversationId to seenAtMs
        }
        val replaced = mutableListOf<Map<Long, Long>>()
        override suspend fun replaceAll(entries: Map<Long, Long>) {
            replaced += entries
        }
    }

    private class FakeGroupPresenceLastSeenStore : GroupPresenceLastSeenStore {
        override val flow: Flow<Map<Pair<Long, String>, Long>> = flowOf(emptyMap())
        val recorded = mutableListOf<Triple<Long, String, Long>>()
        override suspend fun record(
            conversationId: Long,
            memberAddress: String,
            seenAtMs: Long,
        ) {
            recorded += Triple(conversationId, memberAddress, seenAtMs)
        }
        val replaced = mutableListOf<Map<Pair<Long, String>, Long>>()
        override suspend fun replaceAll(entries: Map<Pair<Long, String>, Long>) {
            replaced += entries
        }
    }

    private val conversationId = 7L
    private val alice = "+33611111111"
    private val bob = "+33622222222"

    // ──────── 1:1 ────────

    @Test
    fun `a received message stamps last-seen without marking the peer active`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)

        manager.onMessageReceived(conversationId, sentAtMs = 1_000L, nowMs = 2_000L)

        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(store.recorded).containsExactly(conversationId to 1_000L)
    }

    // Kristin confirmed: NO history, latest timestamp only — a
    // second message overwrites the first in the same slot.
    @Test
    fun `a second received message overwrites the first instead of appending history`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)

        manager.onMessageReceived(conversationId, sentAtMs = 1_000L, nowMs = 2_000L)
        manager.onMessageReceived(conversationId, sentAtMs = 3_000L, nowMs = 4_000L)

        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(3_000L)
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 3_000L)
        assertThat(store.recorded).containsExactly(
            conversationId to 1_000L,
            conversationId to 3_000L,
        ).inOrder()
    }

    // A delayed delivery — or the repair re-feeding an old
    // fragment set — must never drag last-seen backwards.
    @Test
    fun `an older received message never regresses a newer last-seen`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 5_000L)
        assertThat(store.recorded).containsExactly(conversationId to 5_000L)

        manager.onMessageReceived(conversationId, sentAtMs = 2_000L, nowMs = 6_000L)

        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(5_000L)
        // No second write: the older message stamped nothing.
        assertThat(store.recorded).containsExactly(conversationId to 5_000L)
    }

    // A send clock ahead of ours must not conjure "Active now"
    // out of a negative age — the stamp is clamped to receipt.
    @Test
    fun `a received message with a future send time is clamped to the receipt time`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)

        manager.onMessageReceived(conversationId, sentAtMs = 9_000L, nowMs = 2_000L)

        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(store.recorded).containsExactly(conversationId to 2_000L)
    }

    // ──────── groups ────────

    @Test
    fun `a received group message stamps that member's last-seen without marking them active`() =
        runTest {
            val store = FakePresenceLastSeenStore()
            val manager = PresenceManager(this, store, null)

            manager.onGroupMessageReceived(conversationId, alice, sentAtMs = 1_000L, nowMs = 2_000L)

            assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
            assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
            // The 1:1 maps stay empty: a group message never lands there.
            assertThat(manager.lastSeenMs.value).isEmpty()
            assertThat(manager.activeConversationIds.value).isEmpty()
            // And nothing lands in the 1:1 store either.
            assertThat(store.recorded).isEmpty()
            assertThat(store.replaced).isEmpty()
        }

    @Test
    fun `received group messages stamp each member on their own clock`() = runTest {
        val manager = PresenceManager(this, null, null)

        manager.onGroupMessageReceived(conversationId, alice, sentAtMs = 1_000L, nowMs = 2_000L)
        manager.onGroupMessageReceived(conversationId, bob, sentAtMs = 2_000L, nowMs = 3_000L)

        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isEqualTo(2_000L)
        assertThat(manager.groupActiveSendersFor(conversationId)).isEmpty()
    }

    @Test
    fun `an older received group message never regresses a member's last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 5_000L)

        manager.onGroupMessageReceived(conversationId, alice, sentAtMs = 2_000L, nowMs = 6_000L)

        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(5_000L)
    }

    // The sender address is canonicalised, so the same number
    // in +1 / no-+1 form is one member.
    @Test
    fun `the same number in plus-1 and no-plus-1 form is one group member for message receipts`() =
        runTest {
            val manager = PresenceManager(this, null, null)
            val usNumber = "+15551234567"

            manager.onGroupMessageReceived(conversationId, usNumber, sentAtMs = 1_000L, nowMs = 2_000L)
            manager.onGroupMessageReceived(conversationId, "5551234567", sentAtMs = 2_000L, nowMs = 3_000L)

            assertThat(manager.groupLastSeenMsFor(conversationId, usNumber)).isEqualTo(2_000L)
            assertThat(manager.groupLastSeenMs.value).containsExactly(
                (conversationId to usNumber.canonicalPhone()),
                2_000L,
            )
        }

    @Test
    fun `a received group message with a future send time is clamped to the receipt time`() =
        runTest {
            val manager = PresenceManager(this, null, null)

            manager.onGroupMessageReceived(conversationId, alice, sentAtMs = 9_000L, nowMs = 2_000L)

            assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(2_000L)
            assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        }

    // Group last-seen persists per member: a received group
    // message records into the group store (never the 1:1
    // store), so a restart keeps each member's stamp.
    @Test
    fun `received group messages persist per member`() = runTest {
        val store = FakePresenceLastSeenStore()
        val groupStore = FakeGroupPresenceLastSeenStore()
        val manager = PresenceManager(this, store, groupStore)

        manager.onGroupMessageReceived(conversationId, alice, sentAtMs = 1_000L, nowMs = 2_000L)
        manager.onGroupMessageReceived(conversationId, bob, sentAtMs = 2_000L, nowMs = 3_000L)

        assertThat(groupStore.recorded).containsExactly(
            Triple(conversationId, alice, 1_000L),
            Triple(conversationId, bob, 2_000L),
        ).inOrder()
        assertThat(store.recorded).isEmpty()
        assertThat(store.replaced).isEmpty()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isEqualTo(2_000L)
    }
}
