/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Avatar-propagation self-heal — the orphan thumbnail
 * buffer's ordering rules: a newer buffered thumbnail is
 * never evicted by an older packet or an older completing
 * burst, and a superseded thumbnail is never buffered.
 */
class ProfilePendingAvatarBufferTest {

    private fun entry(updatedAtMs: Long, hash: String, receivedAtMs: Long = 0L) =
        ProfilePendingAvatarBuffer.Entry(
            updatedAtMs = updatedAtMs,
            hash = hash,
            bytes = byteArrayOf(1, 2, 3),
            receivedAtMs = receivedAtMs,
        )

    @Test fun `an older packet does not evict a newer buffered thumbnail`() {
        val buffer = ProfilePendingAvatarBuffer()
        assertThat(
            buffer.offer("alice", entry(200L, "newhash"), storedUpdatedAtMs = 100L, nowMs = 0L),
        ).isTrue()

        // The delayed OLD profile packet arrives first.
        assertThat(buffer.takeMatching("alice", 100L, "oldhash", nowMs = 1L)).isNull()
        // The newer packet then still finds its thumbnail.
        val taken = buffer.takeMatching("alice", 200L, "newhash", nowMs = 2L)
        assertThat(taken?.hash).isEqualTo("newhash")
        // And it is gone once taken.
        assertThat(buffer.takeMatching("alice", 200L, "newhash", nowMs = 3L)).isNull()
    }

    @Test fun `a superseded burst never evicts the newer buffered thumbnail`() {
        val buffer = ProfilePendingAvatarBuffer()
        buffer.offer("alice", entry(200L, "newhash"), storedUpdatedAtMs = null, nowMs = 0L)

        val offered = buffer.offer(
            "alice",
            entry(150L, "oldhash"),
            storedUpdatedAtMs = null,
            nowMs = 1L,
        )

        assertThat(offered).isFalse()
        assertThat(buffer.takeMatching("alice", 200L, "newhash", nowMs = 2L)?.hash)
            .isEqualTo("newhash")
    }

    @Test fun `a thumbnail older than the stored record is not buffered`() {
        val buffer = ProfilePendingAvatarBuffer()

        val offered = buffer.offer(
            "alice",
            entry(150L, "oldhash"),
            storedUpdatedAtMs = 200L,
            nowMs = 0L,
        )

        assertThat(offered).isFalse()
        assertThat(buffer.takeMatching("alice", 150L, "oldhash", nowMs = 1L)).isNull()
    }

    @Test fun `an equal-or-newer thumbnail replaces the buffered one`() {
        val buffer = ProfilePendingAvatarBuffer()
        buffer.offer("alice", entry(200L, "first"), storedUpdatedAtMs = 200L, nowMs = 0L)
        val offered = buffer.offer(
            "alice",
            entry(300L, "second"),
            storedUpdatedAtMs = 200L,
            nowMs = 1L,
        )
        assertThat(offered).isTrue()
        assertThat(buffer.takeMatching("alice", 200L, "first", nowMs = 2L)).isNull()
        assertThat(buffer.takeMatching("alice", 300L, "second", nowMs = 2L)?.hash)
            .isEqualTo("second")
    }

    @Test fun `an expired thumbnail is removed and never taken`() {
        val buffer = ProfilePendingAvatarBuffer()
        buffer.offer(
            "alice",
            entry(200L, "newhash", receivedAtMs = 0L),
            storedUpdatedAtMs = null,
            nowMs = 0L,
        )
        val afterTtl = ProfilePendingAvatarBuffer.TTL_MS + 1
        assertThat(buffer.takeMatching("alice", 200L, "newhash", nowMs = afterTtl)).isNull()
        // Even a later (clock-corrected) take finds nothing.
        assertThat(buffer.takeMatching("alice", 200L, "newhash", nowMs = 1L)).isNull()
    }
}
