/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The group last-seen store's codec: the persisted map is one
 * comma-joined `conversationId|member=timestampMs` string, so
 * the round-trip, the malformed-input handling, and the cap
 * are the parts worth pinning on plain JVM (the DataStore
 * read/write itself is the same fail-soft pattern as the
 * other small stores).
 */
class GroupPresenceLastSeenStoreTest {

    @Test fun `encode then decode round-trips`() {
        val map = mapOf(
            (7L to "+33611111111") to 1_000L,
            (7L to "+33622222222") to 2_000L,
            (8L to "5551234567") to 3_000L,
        )
        val decoded = DataStoreGroupPresenceLastSeenStore.decode(
            DataStoreGroupPresenceLastSeenStore.encode(map),
        )
        assertThat(decoded).isEqualTo(map)
    }

    @Test fun `encode of an empty map is empty`() {
        assertThat(DataStoreGroupPresenceLastSeenStore.encode(emptyMap())).isEmpty()
    }

    @Test fun `decode of null or blank is empty`() {
        assertThat(DataStoreGroupPresenceLastSeenStore.decode(null)).isEmpty()
        assertThat(DataStoreGroupPresenceLastSeenStore.decode("")).isEmpty()
        assertThat(DataStoreGroupPresenceLastSeenStore.decode("   ")).isEmpty()
    }

    @Test fun `decode drops malformed triples instead of failing the whole read`() {
        // "bad" has no `|`/`=`; "8|+336=xyz" has a non-number
        // timestamp; "|+336=5" has no conversation; "9|=5" has
        // no member; "9|+336=" has no timestamp; "x|+336=5" has
        // a non-number conversation. Only the well-formed triple
        // survives — a hand-edited or partially written value
        // must never wipe the rest.
        val decoded = DataStoreGroupPresenceLastSeenStore.decode(
            "7|+33611111111=1000,bad,8|+336=xyz,|+336=5,9|=5,9|+336=,x|+336=5",
        )
        assertThat(decoded).containsExactly((7L to "+33611111111"), 1_000L)
    }

    @Test fun `decode keeps the well-formed triples around a bad one`() {
        val decoded = DataStoreGroupPresenceLastSeenStore.decode(
            "7|+33611111111=1000,garbage,7|+33622222222=2000",
        )
        assertThat(decoded).containsExactly(
            7L to "+33611111111",
            1_000L,
            7L to "+33622222222",
            2_000L,
        )
    }

    @Test fun `capped keeps the most recently seen members`() {
        val map = (1L..250L).associate { (7L to "member$it") to it }
        val capped = DataStoreGroupPresenceLastSeenStore.capped(map)
        assertThat(capped).hasSize(DataStoreGroupPresenceLastSeenStore.MAX_ENTRIES)
        // The oldest 50 timestamps drop; the newest survive.
        assertThat(capped).doesNotContainKey(7L to "member50")
        assertThat(capped).containsEntry(7L to "member51", 51L)
        assertThat(capped).containsEntry(7L to "member250", 250L)
    }

    @Test fun `capped leaves a map under the cap unchanged`() {
        val map = mapOf((7L to "+33611111111") to 1_000L)
        assertThat(DataStoreGroupPresenceLastSeenStore.capped(map)).isEqualTo(map)
    }
}
