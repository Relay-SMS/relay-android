/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The carrier-blocking backoff: HD/media sends pause at
 * least 24 hours at first (Kristin 2026-12-12 — no
 * 30-minute HD retry), a burst only refreshes, a new
 * episode soon after escalates to the 48-hour cap, and a
 * quiet stretch resets. Automatic nonessential traffic has
 * its own flat 24-hour account-wide gate. State survives a
 * new instance
 * over the same file (process death / ViewModel instances).
 */
class CarrierBlockStoreTest {

    private val now = 1_800_000_000_000L
    private val address = "+15551234567"
    private val minute = 60_000L

    @Test
    fun `first notice blocks for the base pause`() {
        val store = CarrierBlockStore(null)
        val until = store.recordNotice(address, now)

        assertThat(until).isEqualTo(now + CarrierBlockStore.BASE_BLOCK_MS)
        assertThat(store.isBlocked(address, now)).isTrue()
        assertThat(store.isBlocked(address, until - 1)).isTrue()
        assertThat(store.isBlocked(address, until)).isFalse()
        // Account-wide HD gate, plus the separate flat
        // 24-hour automatic-traffic gate. Both first-episode
        // pauses now run the full 24 hours, so they lift
        // together — no shorter HD retry.
        assertThat(store.isBlocked("+15557654321", now)).isTrue()
        assertThat(store.isGloballyBlocked(now)).isTrue()
        assertThat(store.automaticBlockedUntil(now))
            .isEqualTo(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS)
        assertThat(until)
            .isEqualTo(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS)
        assertThat(store.isAutomaticBlocked(until - 1)).isTrue()
        assertThat(store.isAutomaticBlocked(until)).isFalse()
        assertThat(
            store.isAutomaticBlocked(
                now + CarrierBlockStore.AUTOMATIC_BLOCK_MS - 1,
            ),
        ).isTrue()
        assertThat(
            store.isAutomaticBlocked(
                now + CarrierBlockStore.AUTOMATIC_BLOCK_MS,
            ),
        ).isFalse()
    }

    @Test
    fun `address spellings share one backoff`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)

        assertThat(store.isBlocked("5551234567", now)).isTrue()
        assertThat(store.anyBlocked(listOf("+15557654321", "5551234567"), now)).isTrue()
        assertThat(store.anyBlocked(listOf("+15557654321"), now)).isTrue()
    }

    @Test
    fun `a burst inside the episode refreshes without escalating`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        // Three more notices seconds later (the device burst):
        // the window slides, the duration does not grow.
        val until = store.recordNotice(address, now + 5 * minute)

        assertThat(until)
            .isEqualTo(now + 5 * minute + CarrierBlockStore.BASE_BLOCK_MS)
        assertThat(store.automaticBlockedUntil(now))
            .isEqualTo(
                now + 5 * minute + CarrierBlockStore.AUTOMATIC_BLOCK_MS,
            )
    }

    @Test
    fun `a new episode soon after escalates to the cap`() {
        val store = CarrierBlockStore(null)
        var at = now
        val durations = mutableListOf<Long>()
        repeat(5) {
            val until = store.recordNotice(address, at)
            durations += until - at
            // Next episode starts an hour after this one ends.
            at = until + 60 * minute
        }

        // Kristin 2026-12-12: HD/media pause at least 24 h,
        // escalating to the 48 h cap — no 30-minute retry.
        assertThat(durations).containsExactly(
            CarrierBlockStore.BASE_BLOCK_MS,
            CarrierBlockStore.MAX_BLOCK_MS,
            CarrierBlockStore.MAX_BLOCK_MS,
            CarrierBlockStore.MAX_BLOCK_MS,
            CarrierBlockStore.MAX_BLOCK_MS,
        ).inOrder()
        assertThat(CarrierBlockStore.BASE_BLOCK_MS)
            .isEqualTo(24L * 60 * 60 * 1000)
        assertThat(CarrierBlockStore.MAX_BLOCK_MS)
            .isEqualTo(48L * 60 * 60 * 1000)
    }

    @Test
    fun `a quiet day resets to the base pause`() {
        val store = CarrierBlockStore(null)
        val firstUntil = store.recordNotice(address, now)
        val secondUntil = store.recordNotice(address, firstUntil + 60 * minute)
        assertThat(secondUntil - (firstUntil + 60 * minute))
            .isEqualTo(CarrierBlockStore.MAX_BLOCK_MS)

        val later = secondUntil + CarrierBlockStore.ESCALATION_WINDOW_MS + minute
        val thirdUntil = store.recordNotice(address, later)
        assertThat(thirdUntil - later).isEqualTo(CarrierBlockStore.BASE_BLOCK_MS)
    }

    @Test
    fun `the backoff survives a new instance over the same file`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "carrier.txt")
        CarrierBlockStore(file).recordNotice(address, now)

        val reopened = CarrierBlockStore(file)
        assertThat(reopened.isBlocked(address, now + minute)).isTrue()
        assertThat(reopened.blockedUntil(address, now))
            .isEqualTo(now + CarrierBlockStore.BASE_BLOCK_MS)
        assertThat(reopened.automaticBlockedUntil(now))
            .isEqualTo(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS)
    }

    @Test
    fun `a second instance sees the first instance write`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "carrier.txt")
        val reader = CarrierBlockStore(file)
        assertThat(reader.isBlocked(address, now)).isFalse()

        // The receiver's instance writes; the ViewModel's
        // instance (constructed earlier) re-reads on change.
        // The mtime granularity is a second on some
        // filesystems, so stamp the file forward explicitly.
        CarrierBlockStore(file).recordNotice(address, now)
        file.setLastModified(System.currentTimeMillis() + 2_000)

        assertThat(reader.isBlocked(address, now + minute)).isTrue()
    }

    // Per-peer internal pacing (2026-12-11): media-key /
    // mutation fragments reserve cumulative slots per peer;
    // user sends are never delayed but internal traffic
    // yields after them; replaceable signals coalesce.
    // Each test uses its own address: the pacer is
    // process-wide by design.

    @Test
    fun `internal fragments to one peer are spaced, other peers are not`() = runTest {
        val peer = "+15550001111"
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isEqualTo(0L)
        // Second fragment same instant waits one interval
        // (plus jitter, so at least the base interval).
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isAtLeast(CarrierBlockStore.INTERNAL_PACING_MS)
        // A different peer has its own window: no wait.
        val before = currentTime
        CarrierBlockStore.paceInternalSend("+15550002222", now + before)
        assertThat(currentTime).isEqualTo(before)
    }

    @Test
    fun `internal traffic yields after a user send`() = runTest {
        val peer = "+15550003333"
        CarrierBlockStore.noteUserSend(peer, now)
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isEqualTo(CarrierBlockStore.INTERNAL_PACING_MS)
    }

    @Test
    fun `typing signals coalesce inside the window`() {
        val peer = "+15550004444"
        assertThat(
            CarrierBlockStore.tryAcquireSignal(peer, "typing", 1_000L, now),
        ).isTrue()
        assertThat(
            CarrierBlockStore.tryAcquireSignal(peer, "typing", 1_000L, now + 500),
        ).isFalse()
        assertThat(
            CarrierBlockStore.tryAcquireSignal(peer, "typing", 1_000L, now + 1_500),
        ).isTrue()
        // A different kind is a different window.
        assertThat(
            CarrierBlockStore.tryAcquireSignal(peer, "read", 1_000L, now + 500),
        ).isTrue()
    }
}
