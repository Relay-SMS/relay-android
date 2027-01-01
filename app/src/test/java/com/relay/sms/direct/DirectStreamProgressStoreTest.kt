/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.jupiter.api.Test

/** Incoming direct-stream tile state (Kristin, 2026-12-31). */
class DirectStreamProgressStoreTest {

    private fun incoming(
        address: String = "+15550001111",
        transferId: String = "abc123",
        opId: Long = 7L,
        received: Long = 0L,
        total: Long = 12_000_000L,
    ) = DirectStreamProgressStore.Incoming(
        address = address,
        transferId = transferId,
        opId = opId,
        receivedBytes = received,
        totalBytes = total,
    )

    @Test
    fun `begin then progress updates bytes and fraction`() {
        val store = DirectStreamProgressStore()
        store.begin(incoming())
        store.progress("+15550001111", 7L, 6_000_000L)
        val entry = store.incoming.value.single()
        assertEquals(6_000_000L, entry.receivedBytes)
        assertEquals(0.5f, entry.fraction, 0.001f)
    }

    @Test
    fun `progress clamps to total and ignores other ops`() {
        val store = DirectStreamProgressStore()
        store.begin(incoming())
        store.progress("+15550001111", 99L, 5L)
        assertEquals(0L, store.incoming.value.single().receivedBytes)
        store.progress("+15550001111", 7L, 99_000_000L)
        assertEquals(
            12_000_000L,
            store.incoming.value.single().receivedBytes,
        )
        assertEquals(1f, store.incoming.value.single().fraction, 0.001f)
    }

    @Test
    fun `re-begin replaces the same op instead of duplicating`() {
        val store = DirectStreamProgressStore()
        store.begin(incoming(received = 10L))
        store.begin(incoming(received = 0L))
        assertEquals(1, store.incoming.value.size)
        assertEquals(0L, store.incoming.value.single().receivedBytes)
    }

    @Test
    fun `cancel retire by transfer is case insensitive`() {
        val store = DirectStreamProgressStore()
        store.begin(incoming(transferId = "ABC123"))
        store.retireTransfer("+15550001111", "abc123")
        assertTrue(store.incoming.value.isEmpty())
    }

    @Test
    fun `retire address drops only that peer`() {
        val store = DirectStreamProgressStore()
        store.begin(incoming())
        store.begin(incoming(address = "+15550002222", opId = 8L))
        store.retireAddress("+15550001111")
        assertEquals(
            "+15550002222",
            store.incoming.value.single().address,
        )
    }
}
