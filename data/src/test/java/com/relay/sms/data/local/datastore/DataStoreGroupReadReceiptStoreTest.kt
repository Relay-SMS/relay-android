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
 * Round 69 — the group read store's codec and merge: the
 * persisted map is one comma-joined
 * `conversationId|member=timestampMs` string, so the
 * round-trip, the malformed-input handling, and the
 * max-keeping merge are the parts worth pinning on plain JVM
 * (the DataStore read/write itself is the same fail-soft
 * pattern as the other small stores).
 */
class DataStoreGroupReadReceiptStoreTest {

    private val map = mapOf(
        11L to mapOf("+33612345678" to 1_000L, "+33687654321" to 2_000L),
        12L to mapOf("+33612345678" to 3_000L),
    )

    @Test fun `encode then decode round-trips`() {
        val decoded = DataStoreGroupReadReceiptStore.decode(
            DataStoreGroupReadReceiptStore.encode(map),
        )
        assertThat(decoded).isEqualTo(map)
    }

    @Test fun `encode of an empty map is empty`() {
        assertThat(DataStoreGroupReadReceiptStore.encode(emptyMap())).isEmpty()
    }

    @Test fun `decode of null or blank is empty`() {
        assertThat(DataStoreGroupReadReceiptStore.decode(null)).isEmpty()
        assertThat(DataStoreGroupReadReceiptStore.decode("")).isEmpty()
        assertThat(DataStoreGroupReadReceiptStore.decode("   ")).isEmpty()
    }

    @Test fun `decode drops malformed triples instead of failing the whole read`() {
        // "bad" has no `|` or `=`; "11|member=xyz" is not a
        // number; "xx|member=5" has no numeric conversation;
        // "11|=5" has no member; "11|member=" has no timestamp.
        // Only the well-formed triple survives — a hand-edited
        // or partially written value must never wipe the rest.
        val decoded = DataStoreGroupReadReceiptStore.decode(
            "11|+33612345678=1000,bad,11|+33687654321=xyz,xx|+33612345678=5,11|=5,11|+33612345678=",
        )
        assertThat(decoded).isEqualTo(mapOf(11L to mapOf("+33612345678" to 1_000L)))
    }

    @Test fun `decode keeps the well-formed triples around a bad one`() {
        val decoded = DataStoreGroupReadReceiptStore.decode(
            "11|+33612345678=1000,garbage,12|+33612345678=2000",
        )
        assertThat(decoded).isEqualTo(
            mapOf(
                11L to mapOf("+33612345678" to 1_000L),
                12L to mapOf("+33612345678" to 2_000L),
            ),
        )
    }

    @Test fun `merged adds a new member without touching the others`() {
        val merged = DataStoreGroupReadReceiptStore.merged(
            map,
            11L,
            "+33600000000",
            4_000L,
        )
        assertThat(merged[11L]).containsExactly(
            "+33612345678",
            1_000L,
            "+33687654321",
            2_000L,
            "+33600000000",
            4_000L,
        )
        assertThat(merged[12L]).isEqualTo(mapOf("+33612345678" to 3_000L))
    }

    @Test fun `merged keeps the max when a delayed older receipt arrives`() {
        val merged = DataStoreGroupReadReceiptStore.merged(
            map,
            11L,
            "+33612345678",
            500L,
        )
        assertThat(merged[11L]).containsExactly(
            "+33612345678",
            1_000L,
            "+33687654321",
            2_000L,
        )
    }

    @Test fun `merged advances the watermark when a newer receipt arrives`() {
        val merged = DataStoreGroupReadReceiptStore.merged(
            map,
            12L,
            "+33612345678",
            9_000L,
        )
        assertThat(merged[12L]).containsExactly("+33612345678", 9_000L)
    }
}
