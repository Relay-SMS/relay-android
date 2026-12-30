/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.GroupPresenceLastSeenStore
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 67 — last active / presence (receive side): VIEWING
 * marks the peer active and stamps the activity time, STOP
 * clears the active mark but keeps the timestamp (the header
 * falls back to "Last seen …"), and a lost STOP expires the
 * active mark after 10 minutes while the timestamp survives. Round
 * 72 — receiving is never gated on the toggle: the toggle
 * controls whether this phone SENDS presence, not whether it
 * shows the peer's. Virtual time ([runTest]): the expiry job
 * runs on the test scope, so [advanceTimeBy] drives it exactly.
 */
class PresenceManagerTest {

    private class FakePresenceLastSeenStore(
        initial: Map<Long, Long> = emptyMap(),
    ) : PresenceLastSeenStore {
        // The flow is fixed at the initial map: `record` logs the
        // write but does not feed it back, so a test can hold the
        // persisted map stale while the in-memory value moves —
        // the merge test below needs exactly that split.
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

    private class FakeGroupPresenceLastSeenStore(
        initial: Map<Pair<Long, String>, Long> = emptyMap(),
    ) : GroupPresenceLastSeenStore {
        // Fixed at the initial map, like the 1:1 fake: `record`
        // logs the write but does not feed it back, so a test
        // can hold the persisted map stale while the in-memory
        // value moves.
        override val flow: Flow<Map<Pair<Long, String>, Long>> = flowOf(initial)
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

    @Test
    fun `VIEWING marks the peer active and stamps the time`() = runTest {
        val manager = PresenceManager(this, null, null)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isNull()

        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
        assertThat(manager.activeConversationIds.value).containsExactly(conversationId)
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 1_000L)
    }

    @Test
    fun `direct heartbeat VIEWING persists at most once a minute`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)

        // Heartbeats every 10s while the peer views over
        // direct: in-memory last-seen tracks every beat,
        // the persisted copy writes once.
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 100_000L)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 110_000L)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 120_000L)
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(120_000L)
        assertThat(store.recorded).containsExactly(conversationId to 100_000L)

        // A minute after the last persist, the next beat
        // writes again; STOP always writes.
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 160_000L)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 165_000L)
        assertThat(store.recorded).containsExactly(
            conversationId to 100_000L,
            conversationId to 160_000L,
            conversationId to 165_000L,
        ).inOrder()
    }

    @Test
    fun `STOP clears the active mark but keeps the timestamp`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 2_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        // The STOP stamps the time too: the peer was viewing until now.
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
        assertThat(manager.activeConversationIds.value).isEmpty()
    }

    @Test
    fun `a repeated STOP is a no-op and never errors`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        // Even a bare STOP stamps the activity: the peer was here.
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    @Test
    fun `a lost STOP expires the active mark after 10 minutes but keeps last seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        // No heartbeat: just before the 10 minute expiry, still
        // active.
        advanceTimeBy(599_999L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isTrue()

        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        // Expiry only ends "Active now": the timestamp survives
        // for "Last seen …".
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    @Test
    fun `a refresh VIEWING re-arms the expiry`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        advanceTimeBy(20_000L)
        // A refresh VIEWING (real activity) lands: the peer must
        // stay active another full 10 minutes from here, not die
        // at the first job.
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 21_000L)
        advanceTimeBy(599_999L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(21_000L)
        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(21_000L)
    }

    // Round 72 — sending-only gating: incoming presence lands
    // whether or not this phone's own toggle is on (the manager
    // no longer reads settings at all). The send side is what
    // the toggle closes — see the thread ViewModel's gate.
    @Test
    fun `incoming presence is recorded regardless of the toggle`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
        assertThat(manager.activeConversationIds.value).containsExactly(conversationId)
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 1_000L)
    }

    @Test
    fun `two conversations are tracked independently`() = runTest {
        val manager = PresenceManager(this, null, null)
        val otherId = 8L
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        manager.onPresenceReceived(otherId, viewing = true, nowMs = 1_000L)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 2_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
        assertThat(manager.isActive(otherId)).isTrue()
        assertThat(manager.lastSeenMsFor(otherId)).isEqualTo(1_000L)
    }

    @Test
    fun `a STOP after expiry does not resurrect the active mark`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        advanceTimeBy(600_000L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 601_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(601_000L)
    }

    // Round 69 — a VIEWING receipt persists the timestamp, so
    // it survives a restart or an install-over.
    @Test
    fun `VIEWING persists the timestamp`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(store.recorded).containsExactly(conversationId to 1_000L)
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    // Round 69 — the last-seen timestamp is persisted: a STOP
    // stamps it too, so the "Last seen …" fallback survives.
    @Test
    fun `STOP persists the timestamp as well`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)
        manager.onPresenceReceived(conversationId, viewing = false, nowMs = 2_000L)
        assertThat(store.recorded).containsExactly(conversationId to 2_000L)
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
    }

    // Round 69 — hydration: a fresh manager restores the
    // persisted timestamps, so the header shows "Last seen …"
    // after a restart before the peer's next VIEWING.
    @Test
    fun `hydration restores the persisted last-seen timestamp`() = runTest {
        val store = FakePresenceLastSeenStore(initial = mapOf(conversationId to 1_000L))
        val manager = PresenceManager(this, store, null)
        runCurrent()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    // Round 69 — the "Active now" set stays in-memory only: a
    // fresh manager hydrates last-seen but must NOT resurrect
    // the peer as active after a restart.
    @Test
    fun `hydration does not restore the active set`() = runTest {
        val store = FakePresenceLastSeenStore(initial = mapOf(conversationId to 1_000L))
        val manager = PresenceManager(this, store, null)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(1_000L)
    }

    // Round 69 — in-memory wins on conflict: a presence that
    // landed between construction and the hydration load is
    // newer than anything persisted, so the merge keeps it.
    @Test
    fun `a newer in-memory value wins over a stale persisted value`() = runTest {
        val store = FakePresenceLastSeenStore(initial = mapOf(conversationId to 1_000L))
        val manager = PresenceManager(this, store, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 2_000L)
        runCurrent()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(2_000L)
    }

    // Round 72 — sending-only gating: the snapshot lands
    // whether or not this phone's own toggle is on (the manager
    // no longer reads settings at all), and it persists
    // wholesale like before.
    @Test
    fun `a snapshot lands regardless of the toggle`() = runTest {
        val store = FakePresenceLastSeenStore()
        val manager = PresenceManager(this, store, null)
        manager.applySnapshot(mapOf(conversationId to 5_000L), nowMs = 700_000L)
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 5_000L)
        assertThat(manager.activeConversationIds.value).isEmpty()
        assertThat(store.replaced).containsExactly(mapOf(conversationId to 5_000L))
    }

    // ──────── groups (round 72) ────────

    private val alice = "+33611111111"
    private val bob = "+33622222222"

    // A group VIEWING marks that member active and stamps their
    // time; a STOP clears their active mark but keeps the
    // timestamp — the per-member mirror of the 1:1 path.
    @Test
    fun `a group VIEWING marks that member active and a STOP clears only them`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isTrue()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(manager.groupActiveSendersFor(conversationId)).containsExactly(alice)
        assertThat(manager.groupActiveSenders.value).containsExactly(conversationId, setOf(alice))

        manager.onGroupPresenceReceived(conversationId, alice, viewing = false, nowMs = 2_000L)
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(2_000L)
        assertThat(manager.groupActiveSendersFor(conversationId)).isEmpty()
        assertThat(manager.groupActiveSenders.value).isEmpty()
    }

    // Two members in one group are tracked independently: one
    // stopping leaves the other active, and the 1:1 maps never
    // see a group receipt.
    @Test
    fun `two members in one group are tracked independently`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(conversationId, bob, viewing = true, nowMs = 1_000L)
        assertThat(manager.groupActiveSendersFor(conversationId)).containsExactly(alice, bob)

        manager.onGroupPresenceReceived(conversationId, alice, viewing = false, nowMs = 2_000L)
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.isGroupMemberActive(conversationId, bob)).isTrue()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(2_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isEqualTo(1_000L)
        // The 1:1 maps stay empty: a group receipt never lands there.
        assertThat(manager.activeConversationIds.value).isEmpty()
        assertThat(manager.lastSeenMs.value).isEmpty()
    }

    // A lost STOP expires the member's active mark after
    // 10 minutes while their timestamp survives — each member
    // on their own clock, like group typing.
    @Test
    fun `a lost group STOP expires that member after 10 minutes`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(conversationId, bob, viewing = true, nowMs = 1_000L)
        advanceTimeBy(20_000L)
        // Bob refreshes: Alice must die at her own 10 minutes,
        // Bob stays.
        manager.onGroupPresenceReceived(conversationId, bob, viewing = true, nowMs = 21_000L)
        advanceTimeBy(580_000L)
        runCurrent()
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.isGroupMemberActive(conversationId, bob)).isTrue()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isEqualTo(21_000L)
    }

    // The sender address is canonicalised, so the same number
    // in +1 / no-+1 form is one member.
    @Test
    fun `the same number in plus-1 and no-plus-1 form is one group member`() = runTest {
        val manager = PresenceManager(this, null, null)
        val usNumber = "+15551234567"
        manager.onGroupPresenceReceived(conversationId, usNumber, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(conversationId, "5551234567", viewing = false, nowMs = 2_000L)
        assertThat(manager.isGroupMemberActive(conversationId, usNumber)).isFalse()
        assertThat(manager.groupLastSeenMsFor(conversationId, usNumber)).isEqualTo(2_000L)
        assertThat(manager.groupActiveSendersFor(conversationId)).isEmpty()
    }

    // Group last-seen persists per member: VIEWING and STOP
    // both record into the group store (never the 1:1 store),
    // so a restart keeps the member's "Last seen …".
    @Test
    fun `group presence persists per member`() = runTest {
        val store = FakePresenceLastSeenStore()
        val groupStore = FakeGroupPresenceLastSeenStore()
        val manager = PresenceManager(this, store, groupStore)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = false, nowMs = 2_000L)
        assertThat(groupStore.recorded).containsExactly(
            Triple(conversationId, alice, 1_000L),
            Triple(conversationId, alice, 2_000L),
        ).inOrder()
        assertThat(store.recorded).isEmpty()
        assertThat(store.replaced).isEmpty()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(2_000L)
    }

    // A group boot-answer STOP stamps nothing and persists
    // nothing: the arrival time is not the member's last-seen.
    @Test
    fun `a group boot-answer STOP persists nothing`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore()
        val manager = PresenceManager(this, null, groupStore)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(
            conversationId,
            alice,
            viewing = false,
            nowMs = 2_000L,
            stampLastSeen = false,
        )
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(groupStore.recorded).containsExactly(
            Triple(conversationId, alice, 1_000L),
        )
    }

    // Hydration: a fresh manager restores the persisted
    // per-member timestamps, so the header shows each member's
    // "Last seen …" after a restart — without resurrecting
    // anyone as active.
    @Test
    fun `hydration restores group last-seen without the active set`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore(
            initial = mapOf((conversationId to alice) to 1_000L),
        )
        val manager = PresenceManager(this, null, groupStore)
        runCurrent()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(1_000L)
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.groupActiveSenders.value).isEmpty()
    }

    // In-memory wins on conflict, per member: a group presence
    // that landed between construction and the hydration load
    // is newer than anything persisted, so the merge keeps it.
    @Test
    fun `a newer in-memory group value wins over a stale persisted one`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore(
            initial = mapOf((conversationId to alice) to 1_000L),
        )
        val manager = PresenceManager(this, null, groupStore)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 2_000L)
        runCurrent()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(2_000L)
    }

    // The group snapshot persists wholesale: a member it drops
    // leaves the store too, so a restart cannot resurrect them
    // from the persisted copy.
    @Test
    fun `a group snapshot persists wholesale via replaceAll`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore(
            initial = mapOf(
                (conversationId to alice) to 1_000L,
                (conversationId to bob) to 1_000L,
            ),
        )
        val manager = PresenceManager(this, null, groupStore)
        runCurrent()
        manager.applyGroupSnapshot(
            mapOf((conversationId to alice) to 5_000L),
            nowMs = 100_000L,
        )
        assertThat(groupStore.replaced).containsExactly(
            mapOf((conversationId to alice) to 5_000L),
        )
        assertThat(groupStore.recorded).isEmpty()
    }

    // The backfill snapshot merges the persisted group map
    // with the in-memory one (in-memory wins), so restored
    // entries ride a snapshot requested before hydration
    // finished.
    @Test
    fun `groupLastSeenSnapshot merges persisted and in-memory`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore(
            initial = mapOf(
                (conversationId to alice) to 1_000L,
                (conversationId to bob) to 1_500L,
            ),
        )
        val manager = PresenceManager(this, null, groupStore)
        // No runCurrent: hydration has not landed yet, but the
        // snapshot still carries the persisted entries. Alice's
        // live receipt is newer and wins over her persisted one.
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 2_000L)
        assertThat(manager.groupLastSeenSnapshot()).containsExactly(
            conversationId to alice,
            2_000L,
            conversationId to bob,
            1_500L,
        )
    }

    // A reported group last-viewed time persists per member,
    // like a presence receipt.
    @Test
    fun `a reported group last-seen persists`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore()
        val manager = PresenceManager(this, null, groupStore)
        manager.recordReportedGroupLastSeen(conversationId, alice, 3_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(3_000L)
        assertThat(groupStore.recorded).containsExactly(
            Triple(conversationId, alice, 3_000L),
        )
    }

    // The group snapshot replaces the per-member maps wholesale:
    // a member it does not name drops out, and the values are
    // used verbatim (never re-stamped with the receipt time).
    @Test
    fun `a group snapshot replaces the per-member maps wholesale`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        manager.onGroupPresenceReceived(conversationId, bob, viewing = true, nowMs = 1_000L)

        manager.applyGroupSnapshot(
            mapOf((conversationId to alice) to 5_000L),
            nowMs = 100_000L,
        )
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(5_000L)
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isNull()
        assertThat(manager.groupLastSeenMs.value)
            .containsExactly((conversationId to alice), 5_000L)
    }

    // The group snapshot re-derives the active set from its own
    // timestamps: a recent entry counts as viewing, a stale one
    // reads as last-seen only — and the 1:1 maps are untouched.
    @Test
    fun `a group snapshot marks recent members active and leaves 1-1 alone`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 699_000L)
        manager.applyGroupSnapshot(
            mapOf(
                (conversationId to alice) to 699_000L,
                (conversationId to bob) to 50_000L,
            ),
            nowMs = 700_000L,
        )
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isTrue()
        assertThat(manager.isGroupMemberActive(conversationId, bob)).isFalse()
        assertThat(manager.groupLastSeenMsFor(conversationId, bob)).isEqualTo(50_000L)
        // The 1:1 snapshot never touches the group maps, and the
        // group snapshot never touches the 1:1 maps.
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(699_000L)
    }

    // An empty group snapshot is a real state: it clears the
    // per-member maps.
    @Test
    fun `an empty group snapshot clears the per-member maps`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(conversationId, alice, viewing = true, nowMs = 1_000L)
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isTrue()

        manager.applyGroupSnapshot(emptyMap(), nowMs = 100_000L)
        assertThat(manager.groupLastSeenMs.value).isEmpty()
        assertThat(manager.groupActiveSenders.value).isEmpty()
    }

    // A group snapshot-active member expires after 10 minutes
    // like a live receipt, while their timestamp survives.
    @Test
    fun `a group snapshot-active member expires after 10 minutes`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.applyGroupSnapshot(
            mapOf((conversationId to alice) to 99_000L),
            nowMs = 100_000L,
        )
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isTrue()

        advanceTimeBy(600_000L)
        runCurrent()
        assertThat(manager.isGroupMemberActive(conversationId, alice)).isFalse()
        assertThat(manager.groupLastSeenMsFor(conversationId, alice)).isEqualTo(99_000L)
    }

    // Round 71 — the snapshot replaces the map wholesale: a
    // conversation it does not name drops out, and the values
    // are used verbatim (never re-stamped with the receipt time).
    @Test
    fun `a snapshot replaces the last-seen map wholesale`() = runTest {
        val manager = PresenceManager(this, null, null)
        val otherId = 8L
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        manager.onPresenceReceived(otherId, viewing = true, nowMs = 1_000L)

        manager.applySnapshot(mapOf(conversationId to 5_000L), nowMs = 100_000L)
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(5_000L)
        assertThat(manager.lastSeenMsFor(otherId)).isNull()
        assertThat(manager.lastSeenMs.value).containsExactly(conversationId, 5_000L)
    }

    // Round 71 — the snapshot re-derives the active set from
    // its own timestamps: a recent entry counts as viewing, a
    // stale one reads as last-seen only.
    @Test
    fun `a snapshot marks recent entries active and stale ones last-seen only`() = runTest {
        val manager = PresenceManager(this, null, null)
        val otherId = 8L
        manager.applySnapshot(
            mapOf(conversationId to 699_000L, otherId to 50_000L),
            nowMs = 700_000L,
        )
        assertThat(manager.isActive(conversationId)).isTrue()
        assertThat(manager.isActive(otherId)).isFalse()
        assertThat(manager.lastSeenMsFor(otherId)).isEqualTo(50_000L)
    }

    // Round 71 — an entry that was active from a live receipt
    // drops out of the active set when the snapshot carries a
    // stale timestamp for it: the active set follows the new
    // map, so no mark outlives its timestamp.
    @Test
    fun `a snapshot with a stale timestamp clears a live active mark`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 699_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        manager.applySnapshot(mapOf(conversationId to 50_000L), nowMs = 700_000L)
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(50_000L)
    }

    // Round 71 — an empty snapshot is a real state: it clears
    // the map and the active set.
    @Test
    fun `an empty snapshot clears the map and the active set`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(conversationId, viewing = true, nowMs = 1_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        manager.applySnapshot(emptyMap(), nowMs = 100_000L)
        assertThat(manager.lastSeenMs.value).isEmpty()
        assertThat(manager.activeConversationIds.value).isEmpty()
    }

    // Round 71 — a snapshot-active entry expires after
    // 10 minutes like a live receipt, while its timestamp
    // survives for "Last seen …".
    @Test
    fun `a snapshot-active entry expires after 10 minutes`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.applySnapshot(mapOf(conversationId to 99_000L), nowMs = 100_000L)
        assertThat(manager.isActive(conversationId)).isTrue()

        advanceTimeBy(600_000L)
        runCurrent()
        assertThat(manager.isActive(conversationId)).isFalse()
        assertThat(manager.lastSeenMsFor(conversationId)).isEqualTo(99_000L)
    }

    // Round 71 — the snapshot persists wholesale: the dropped
    // conversation leaves the store too, so a restart cannot
    // resurrect it from the persisted copy.
    @Test
    fun `a snapshot persists wholesale via replaceAll`() = runTest {
        val store = FakePresenceLastSeenStore(initial = mapOf(conversationId to 1_000L, 8L to 1_000L))
        val manager = PresenceManager(this, store, null)
        runCurrent()
        manager.applySnapshot(mapOf(conversationId to 5_000L), nowMs = 100_000L)
        assertThat(store.replaced).containsExactly(mapOf(conversationId to 5_000L))
        assertThat(store.recorded).isEmpty()
    }
}
