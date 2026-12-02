/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.GroupPresenceLastSeenStore
import io.mockk.coEvery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — the presence-snapshot glue: the persisted
 * last-seen map becomes the `presence_snapshot` entries. The
 * store is the source of truth (the phone is authoritative);
 * the glue only maps ids to decimal strings and orders the
 * entries most-recently-seen first. The glue reads the store's
 * throwing [snapshot] (not the fail-soft flow): a read failure
 * throws here, so the caller skips the frame instead of
 * sending an empty snapshot that would wrongly clear the
 * receiver's map.
 */
class RepositoryE2eSyncSourcePresenceTest {

    private class FakeGroupPresenceLastSeenStore(
        initial: Map<Pair<Long, String>, Long>,
    ) : GroupPresenceLastSeenStore {
        override val flow: Flow<Map<Pair<Long, String>, Long>> = flowOf(initial)
        override suspend fun record(
            conversationId: Long,
            memberAddress: String,
            seenAtMs: Long,
        ) = Unit
        override suspend fun replaceAll(entries: Map<Pair<Long, String>, Long>) = Unit
    }

    @Test fun `presenceSnapshot maps the stored map to entries most recent first`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.lastSeen.snapshot() } returns mapOf(
            12L to 1_793_000_000_000L,
            34L to 1_793_000_000_100L,
            56L to 1_793_000_000_050L,
        )

        val entries = harness.source.presenceSnapshot()

        assertThat(entries.map { it.conversationId })
            .containsExactly("34", "56", "12").inOrder()
        assertThat(entries.map { it.lastSeen })
            .containsExactly(1_793_000_000_100L, 1_793_000_000_050L, 1_793_000_000_000L)
            .inOrder()
    }

    @Test fun `presenceSnapshot is empty when the phone has no last-seen`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.lastSeen.snapshot() } returns emptyMap()

        assertThat(harness.source.presenceSnapshot()).isEmpty()
    }

    @Test fun `presenceSnapshot throws when the store read fails`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.lastSeen.snapshot() } throws IllegalStateException("store unreadable")

        // The throw must reach the caller (SyncEngine), which
        // skips the frame — it must NOT degrade to an empty
        // snapshot, which would wrongly clear the receiver's map.
        val thrown = try {
            harness.source.presenceSnapshot()
            null
        } catch (t: IllegalStateException) {
            t
        }
        assertThat(thrown).isNotNull()
        assertThat(thrown?.message).isEqualTo("store unreadable")
    }

    // Round 72 — the group half: the manager's per-member map
    // joins the entries, each with its sender, merged
    // most-recently-seen first with the 1:1 half.
    @Test fun `presenceSnapshot carries group members with their sender`() = runTest {
        val manager = com.relay.sms.e2e.PresenceManager(this, null, null)
        val harness = RepositoryE2eSyncSourceHarness(presenceManager = manager)
        coEvery { harness.lastSeen.snapshot() } returns mapOf(
            12L to 1_793_000_000_000L,
        )
        manager.onGroupPresenceReceived(34L, "+33611111111", viewing = true, nowMs = 1_793_000_000_100L)
        manager.onGroupPresenceReceived(34L, "+33622222222", viewing = true, nowMs = 1_793_000_000_050L)

        val entries = harness.source.presenceSnapshot()

        assertThat(entries.map { it.conversationId to it.sender })
            .containsExactly(
                "34" to "+33611111111",
                "34" to "+33622222222",
                "12" to null,
            ).inOrder()
        assertThat(entries.map { it.lastSeen })
            .containsExactly(1_793_000_000_100L, 1_793_000_000_050L, 1_793_000_000_000L)
            .inOrder()
    }

    // The group half is persisted: entries restored from the
    // group store ride the snapshot even when no live group
    // receipt has landed since the restart (hydration may not
    // have completed when the snapshot is requested).
    @Test fun `presenceSnapshot carries restored group entries`() = runTest {
        val groupStore = FakeGroupPresenceLastSeenStore(
            initial = mapOf((34L to "+33611111111") to 1_793_000_000_100L),
        )
        val manager = com.relay.sms.e2e.PresenceManager(this, null, groupStore)
        val harness = RepositoryE2eSyncSourceHarness(presenceManager = manager)
        coEvery { harness.lastSeen.snapshot() } returns emptyMap()

        val entries = harness.source.presenceSnapshot()

        assertThat(entries.map { it.conversationId to it.sender })
            .containsExactly("34" to "+33611111111")
        assertThat(entries.single().lastSeen).isEqualTo(1_793_000_000_100L)
    }

    // Round 72 — without a manager the snapshot stays 1:1-only
    // (the hand-constructed source in the other tests).
    @Test fun `presenceSnapshot without a manager sends 1-1 entries only`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.lastSeen.snapshot() } returns mapOf(12L to 1_793_000_000_000L)

        val entries = harness.source.presenceSnapshot()

        assertThat(entries).hasSize(1)
        assertThat(entries.single().sender).isNull()
    }
}
