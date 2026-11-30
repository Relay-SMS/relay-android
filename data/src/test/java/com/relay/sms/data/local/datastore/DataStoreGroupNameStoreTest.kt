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
 * Round 71 — the group-name store's codec and merge: the
 * persisted map is one comma-joined
 * `groupId|updatedAtMs|sender|base64url(name)` string, so the
 * round-trip, the malformed-input handling, and the
 * last-writer-wins merge are the parts worth pinning on plain
 * JVM (the DataStore read/write itself is the same fail-soft
 * pattern as the other small stores).
 */
class DataStoreGroupNameStoreTest {

    private val groupA = "0123456789abcdef0123456789abcdef"
    private val groupB = "fedcba9876543210fedcba9876543210"
    private val bob = "+33612345678"
    private val carol = "+33687654321"

    private val map = mapOf(
        groupA to GroupNameStore.Record("Family", 1_000L, bob),
        groupB to GroupNameStore.Record(null, 2_000L, carol),
    )

    @Test fun `encode then decode round-trips`() {
        val decoded = DataStoreGroupNameStore.decode(
            DataStoreGroupNameStore.encode(map),
        )
        assertThat(decoded).isEqualTo(map)
    }

    @Test fun `encode of an empty map is empty`() {
        assertThat(DataStoreGroupNameStore.encode(emptyMap())).isEmpty()
    }

    @Test fun `decode of null or blank is empty`() {
        assertThat(DataStoreGroupNameStore.decode(null)).isEmpty()
        assertThat(DataStoreGroupNameStore.decode("")).isEmpty()
        assertThat(DataStoreGroupNameStore.decode("   ")).isEmpty()
    }

    @Test fun `decode drops malformed quadruples instead of failing the whole read`() {
        // "bad" has no `|`; "groupA|xyz|bob|..." is not a number;
        // "|1000|bob|..." has no group id; "groupA|1000||..." has
        // no sender; "groupA|1000|bob|!!!" is not base64. Only
        // the well-formed quadruple survives — a hand-edited or
        // partially written value must never wipe the rest.
        val encodedName = "RmFtaWx5"
        val decoded = DataStoreGroupNameStore.decode(
            "$groupA|1000|$bob|$encodedName,bad,$groupA|xyz|$bob|$encodedName," +
                "|1000|$bob|$encodedName,$groupA|1000||$encodedName,$groupA|1000|$bob|!!!",
        )
        assertThat(decoded).isEqualTo(
            mapOf(groupA to GroupNameStore.Record("Family", 1_000L, bob)),
        )
    }

    @Test fun `a name containing separators round-trips`() {
        val tricky = mapOf(groupA to GroupNameStore.Record("A, B | C = D", 1_000L, bob))
        val decoded = DataStoreGroupNameStore.decode(DataStoreGroupNameStore.encode(tricky))
        assertThat(decoded).isEqualTo(tricky)
    }

    @Test fun `merged adds a new group without touching the others`() {
        val merged = DataStoreGroupNameStore.merged(map, groupA, "Hiking", 3_000L, bob)
        assertThat(merged[groupA]).isEqualTo(GroupNameStore.Record("Hiking", 3_000L, bob))
        assertThat(merged[groupB]).isEqualTo(GroupNameStore.Record(null, 2_000L, carol))
    }

    @Test fun `merged keeps the newer rename when a delayed older one arrives`() {
        val merged = DataStoreGroupNameStore.merged(map, groupA, "Stale", 500L, carol)
        assertThat(merged[groupA]).isEqualTo(GroupNameStore.Record("Family", 1_000L, bob))
    }

    @Test fun `merged advances the name when a newer rename arrives`() {
        val merged = DataStoreGroupNameStore.merged(map, groupA, "Hiking", 3_000L, carol)
        assertThat(merged[groupA]).isEqualTo(GroupNameStore.Record("Hiking", 3_000L, carol))
    }

    @Test fun `merged breaks an equal-timestamp tie by the greater sender`() {
        val laterSender = DataStoreGroupNameStore.merged(map, groupA, "Carol wins", 1_000L, carol)
        assertThat(laterSender[groupA]).isEqualTo(GroupNameStore.Record("Carol wins", 1_000L, carol))
        val earlierSender = DataStoreGroupNameStore.merged(
            mapOf(groupA to GroupNameStore.Record("Family", 1_000L, carol)),
            groupA,
            "Bob loses",
            1_000L,
            bob,
        )
        assertThat(earlierSender[groupA]).isEqualTo(GroupNameStore.Record("Family", 1_000L, carol))
    }

    @Test fun `merged stores a cleared name as a real update`() {
        val merged = DataStoreGroupNameStore.merged(map, groupA, null, 3_000L, bob)
        assertThat(merged[groupA]).isEqualTo(GroupNameStore.Record(null, 3_000L, bob))
    }

    @Test fun `merged caps the map at 200 records dropping the oldest`() {
        var current = emptyMap<String, GroupNameStore.Record>()
        for (i in 0 until 250) {
            val groupId = "%032x".format(i.toLong())
            current = DataStoreGroupNameStore.merged(current, groupId, "G$i", i.toLong(), bob)
        }
        assertThat(current).hasSize(DataStoreGroupNameStore.MAX_ENTRIES)
        assertThat(current.keys).doesNotContain("%032x".format(0L))
        assertThat(current.keys).contains("%032x".format(249L))
    }
}
