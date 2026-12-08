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

/** Cancel tombstones persist across instances and expire. */
class HdTransferCancelStoreTest {

    @TempDir
    lateinit var tempDir: File

    private val tid = "0123456789abcdef0123456789abcdef"

    @Test fun `cancel is remembered by a fresh instance`() {
        val file = File(tempDir, "cancelled.txt")
        HdTransferCancelStore(file).cancel(tid)
        assertThat(HdTransferCancelStore(file).isCancelled(tid)).isTrue()
        assertThat(
            HdTransferCancelStore(file).isCancelled(tid.uppercase()),
        ).isTrue()
    }

    @Test fun `unknown transfer is not cancelled`() {
        val store = HdTransferCancelStore(File(tempDir, "cancelled.txt"))
        assertThat(store.isCancelled(tid)).isFalse()
    }

    @Test fun `expired tombstones prune on write`() {
        val file = File(tempDir, "cancelled.txt")
        val store = HdTransferCancelStore(file)
        val now = System.currentTimeMillis()
        store.cancel(tid, now = now)
        store.cancel(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            now = now + HdTransferCancelStore.TTL_MS + 1,
        )
        assertThat(store.isCancelled(tid)).isFalse()
    }
}
