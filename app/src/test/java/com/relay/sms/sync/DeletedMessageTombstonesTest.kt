/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * E2E edit/delete — the tombstone log: recorded deletions are
 * remembered (in memory and across instances over the same
 * dir), replayed as `message_deleted` frames, and bounded.
 */
class DeletedMessageTombstonesTest {

    @Test fun `recorded deletion is contained and replayed as a frame`() {
        val tombstones = DeletedMessageTombstones(dir = null)
        assertThat(tombstones.contains(789L)).isFalse()
        tombstones.record(789L, 123L)
        assertThat(tombstones.contains(789L)).isTrue()
        assertThat(tombstones.conversationIdOf(789L)).isEqualTo(123L)
        assertThat(tombstones.frames()).containsExactly(
            SyncProtocol.MessageDeleted(messageId = "789", conversationId = "123"),
        )
    }

    @Test fun `recording the same message twice keeps one entry`() {
        val tombstones = DeletedMessageTombstones(dir = null)
        tombstones.record(789L, 123L)
        tombstones.record(789L, 123L)
        assertThat(tombstones.frames()).hasSize(1)
    }

    @Test fun `tombstones persist across instances over the same dir`(@TempDir dir: File) {
        DeletedMessageTombstones(dir).record(789L, 123L)
        val reopened = DeletedMessageTombstones(dir)
        assertThat(reopened.contains(789L)).isTrue()
        assertThat(reopened.conversationIdOf(789L)).isEqualTo(123L)
    }

    @Test fun `live instances over one dir never lose each other's entries`(@TempDir dir: File) {
        // The hub has several instances over the one file (the
        // mutation forwarder records peer deletions, the sync
        // source replays them): each must see the others' entries
        // and never overwrite them away.
        val forwarder = DeletedMessageTombstones(dir)
        val source = DeletedMessageTombstones(dir)
        source.record(1L, 10L)
        forwarder.record(2L, 10L)
        assertThat(source.frames().map { it.messageId }).containsExactly("1", "2")
        source.record(3L, 10L)
        assertThat(forwarder.frames().map { it.messageId })
            .containsExactly("1", "2", "3")
        assertThat(DeletedMessageTombstones(dir).frames().map { it.messageId })
            .containsExactly("1", "2", "3")
    }

    @Test fun `old tombstones are forgotten`() {
        var now = 1_700_000_000_000L
        val tombstones = DeletedMessageTombstones(dir = null, nowMs = { now })
        tombstones.record(789L, 123L)
        now += DeletedMessageTombstones.MAX_AGE_MS + 1
        assertThat(tombstones.contains(789L)).isFalse()
        assertThat(tombstones.frames()).isEmpty()
    }

    @Test fun `the log is bounded to the newest entries`() {
        val tombstones = DeletedMessageTombstones(dir = null)
        repeat(DeletedMessageTombstones.MAX_ENTRIES + 5) { index ->
            tombstones.record(index.toLong(), 1L)
        }
        assertThat(tombstones.frames()).hasSize(DeletedMessageTombstones.MAX_ENTRIES)
        assertThat(tombstones.contains(0L)).isFalse()
        assertThat(
            tombstones.contains((DeletedMessageTombstones.MAX_ENTRIES + 4).toLong()),
        ).isTrue()
    }
}
