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
 * Round 73 — the last-viewed store's codec: the persisted map is
 * one comma-joined `id=timestampMs` string, so the round-trip
 * and the malformed-input handling are the parts worth pinning
 * on plain JVM (the DataStore read/write itself is the same
 * fail-soft pattern as the other small stores).
 */
class DataStoreLastViewedStoreTest {

    @Test fun `encode then decode round-trips`() {
        val map = mapOf(7L to 1_000L, 8L to 2_000L, 9L to 3_000L)
        val decoded = DataStoreLastViewedStore.decode(
            DataStoreLastViewedStore.encode(map),
        )
        assertThat(decoded).isEqualTo(map)
    }

    @Test fun `encode of an empty map is empty`() {
        assertThat(DataStoreLastViewedStore.encode(emptyMap())).isEmpty()
    }

    @Test fun `decode of null or blank is empty`() {
        assertThat(DataStoreLastViewedStore.decode(null)).isEmpty()
        assertThat(DataStoreLastViewedStore.decode("")).isEmpty()
        assertThat(DataStoreLastViewedStore.decode("   ")).isEmpty()
    }

    @Test fun `decode drops malformed pairs instead of failing the whole read`() {
        // "bad" has no `=`; "8=xyz" is not a number; "=5" has no
        // id; "9=" has no timestamp. Only the well-formed pair
        // survives — a hand-edited or partially written value
        // must never wipe the rest.
        val decoded = DataStoreLastViewedStore.decode("7=1000,bad,8=xyz,=5,9=")
        assertThat(decoded).containsExactly(7L, 1_000L)
    }

    @Test fun `decode keeps the well-formed pairs around a bad one`() {
        val decoded = DataStoreLastViewedStore.decode("7=1000,garbage,8=2000")
        assertThat(decoded).containsExactly(7L, 1_000L, 8L, 2_000L)
    }
}
