/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Sender retention for chunked transfers: round-trip of the
 * source + metadata, refusal of invalid input, 7-day expiry,
 * and oldest-first eviction over the size cap.
 */
class E2eChunkRetainedStoreTest {

    @TempDir
    lateinit var tempDir: File

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val TID = "0123456789abcdef0123456789abcdef"
        const val TID2 = "fedcba9876543210fedcba9876543210"
        const val BOB = "+33612345678"
    }

    private fun store(
        maxBytes: Long = E2eChunkRetainedStore.MAX_RETAINED_BYTES,
        ttlMs: Long = E2eChunkRetainedStore.TTL_MS,
    ) = E2eChunkRetainedStore(File(tempDir, "chunked_retained"), maxBytes, ttlMs)

    private fun retain(
        store: E2eChunkRetainedStore,
        tid: String = TID,
        size: Int = 100,
        now: Long = NOW,
    ): Boolean = store.retain(
        transferId = tid,
        kind = E2eChunkRequest.KIND_MEDIA,
        extension = "mp4",
        bytes = ByteArray(size) { 7 },
        addresses = listOf(BOB),
        total = 3,
        conversationId = 42L,
        now = now,
    )

    @Test
    fun `retain then get round-trips source and metadata`() {
        val store = store()

        assertThat(retain(store)).isTrue()
        val retained = store.get(TID, NOW)

        assertThat(retained).isNotNull()
        assertThat(retained!!.kind).isEqualTo(E2eChunkRequest.KIND_MEDIA)
        assertThat(retained.extension).isEqualTo("mp4")
        assertThat(retained.total).isEqualTo(3)
        assertThat(retained.addresses).containsExactly(BOB)
        assertThat(retained.conversationId).isEqualTo(42L)
        assertThat(retained.createdAt).isEqualTo(NOW)
        assertThat(retained.file.readBytes()).hasLength(100)
    }

    @Test
    fun `invalid input retains nothing`() {
        val store = store()

        assertThat(retain(store, tid = "../escape")).isFalse()
        assertThat(store.get("../escape", NOW)).isNull()
        assertThat(store.get(TID, NOW)).isNull()
    }

    @Test
    fun `expired entry is refused and deleted`() {
        val store = store(ttlMs = 1_000L)
        retain(store)

        assertThat(store.get(TID, NOW + 1_001L)).isNull()
        assertThat(File(tempDir, "chunked_retained").listFiles()).isEmpty()
    }

    @Test
    fun `prune on write drops expired entries`() {
        val store = store(ttlMs = 1_000L)
        retain(store, tid = TID, now = NOW)

        retain(store, tid = TID2, now = NOW + 2_000L)

        assertThat(store.get(TID, NOW + 2_000L)).isNull()
        assertThat(store.get(TID2, NOW + 2_000L)).isNotNull()
    }

    @Test
    fun `size cap evicts oldest first`() {
        val store = store(maxBytes = 250L)
        retain(store, tid = TID, size = 200, now = NOW)

        retain(store, tid = TID2, size = 200, now = NOW + 1_000L)

        assertThat(store.get(TID, NOW + 1_000L)).isNull()
        assertThat(store.get(TID2, NOW + 1_000L)).isNotNull()
    }

    @Test
    fun `retainPart assembles source once every part arrives`() {
        val store = store()
        fun part(index: Int, bytes: ByteArray) = store.retainPart(
            transferId = TID,
            kind = E2eChunkRequest.KIND_MEDIA,
            extension = "jpg",
            index = index,
            total = 3,
            bytes = bytes,
            addresses = listOf(BOB),
            conversationId = 42L,
            now = NOW,
        )
        assertThat(part(2, byteArrayOf(2, 2))).isTrue()
        // Incomplete: metadata readable, assembled source not yet,
        // individual parts serve resends.
        assertThat(store.getMeta(TID, NOW)).isNotNull()
        assertThat(store.get(TID, NOW)).isNull()
        assertThat(store.partBytes(TID, 2)).isEqualTo(byteArrayOf(2, 2))
        assertThat(store.partBytes(TID, 1)).isNull()

        assertThat(part(1, byteArrayOf(1))).isTrue()
        assertThat(part(3, byteArrayOf(3, 3, 3))).isTrue()
        val retained = store.get(TID, NOW)
        assertThat(retained).isNotNull()
        assertThat(retained!!.file.readBytes())
            .isEqualTo(byteArrayOf(1, 2, 2, 3, 3, 3))
    }

    @Test
    fun `retainPart refuses invalid index and kind`() {
        val store = store()
        assertThat(
            store.retainPart(
                TID, E2eChunkRequest.KIND_MEDIA, "jpg", 4, 3,
                byteArrayOf(1), listOf(BOB), 42L, NOW,
            ),
        ).isFalse()
        assertThat(
            store.retainPart(
                TID, "bogus", "jpg", 1, 3,
                byteArrayOf(1), listOf(BOB), 42L, NOW,
            ),
        ).isFalse()
        assertThat(store.getMeta(TID, NOW)).isNull()
    }
}
