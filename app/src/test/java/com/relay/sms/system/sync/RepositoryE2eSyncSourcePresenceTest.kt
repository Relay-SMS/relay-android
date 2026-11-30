/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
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
}
