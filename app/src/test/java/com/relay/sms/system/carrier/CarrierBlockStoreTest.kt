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
 * Carrier-safe (Kristin 2026-12-15): only automatic Relay
 * traffic pauses, flat 24 hours, no HD escalation — HD/media
 * the user sends is never gated here. Recovery evidence is a
 * delivery report, an accepted user SMS plus a quiet grace
 * period, or cooldown expiry. State survives a new instance
 * over the same file.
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
        // Account-wide automatic-traffic pause.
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
    fun `explicit override resumes signals only until a fresh notice`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        assertThat(store.isSignalBlocked(now)).isTrue()
        assertThat(store.signalBlockedUntil(now))
            .isEqualTo(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS)

        store.allowSignalsAfterExplicitOverride(now + minute)
        assertThat(store.isSignalBlocked(now + minute)).isFalse()
        assertThat(store.signalBlockedUntil(now + minute)).isEqualTo(0L)
        // Broader automatic traffic stays paused.
        assertThat(store.isAutomaticBlocked(now + minute)).isTrue()
        assertThat(store.isBlocked(address, now + minute)).isTrue()

        // A fresh notice re-pauses signals and clears override.
        store.recordNotice(address, now + 2 * minute)
        assertThat(store.isSignalBlocked(now + 2 * minute)).isTrue()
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
    fun `a burst inside the episode does not extend the pause`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        // More notices inside the episode (2026-12-29 audit):
        // the pause ends 24h after the FIRST notice, so
        // refused user texts collecting notices cannot push
        // it out indefinitely.
        val until = store.recordNotice(address, now + 5 * minute)
        val late = store.recordNotice(address, now + 23 * 60 * minute)

        assertThat(until)
            .isEqualTo(now + CarrierBlockStore.BASE_BLOCK_MS)
        assertThat(late)
            .isEqualTo(now + CarrierBlockStore.BASE_BLOCK_MS)
        assertThat(store.automaticBlockedUntil(now))
            .isEqualTo(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS)
    }

    @Test
    fun `every episode is the same flat 24 hours, never escalating`() {
        val store = CarrierBlockStore(null)
        var at = now
        repeat(5) {
            val until = store.recordNotice(address, at)
            assertThat(until - at)
                .isEqualTo(CarrierBlockStore.AUTOMATIC_BLOCK_MS)
            at = until + 60 * minute
        }
        assertThat(CarrierBlockStore.AUTOMATIC_BLOCK_MS)
            .isEqualTo(24L * 60 * 60 * 1000)
    }

    @Test
    fun `delivery report after the notice proves recovery`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        assertThat(store.recoveryDue(now + minute)).isFalse()
        // A message sent before the notice proves nothing.
        assertThat(
            store.recoveryDue(now + minute, deliveredMessageAt = now - minute),
        ).isFalse()
        assertThat(
            store.recoveryDue(now + minute, deliveredMessageAt = now + minute),
        ).isTrue()
    }

    @Test
    fun `accepted user sms plus quiet grace proves recovery`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        store.recordUserSmsSentOk(now + minute)
        assertThat(store.recoveryDue(now + minute)).isFalse()
        assertThat(
            store.recoveryDue(
                now + minute + CarrierBlockStore.RECOVERY_GRACE_MS - 1,
            ),
        ).isFalse()
        assertThat(
            store.recoveryDue(
                now + minute + CarrierBlockStore.RECOVERY_GRACE_MS,
            ),
        ).isTrue()
    }

    @Test
    fun `fresh notice invalidates recovery evidence`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        store.recordUserSmsSentOk(now + minute)
        store.recordNotice(address, now + 2 * minute)
        assertThat(
            store.recoveryDue(
                now + minute + CarrierBlockStore.RECOVERY_GRACE_MS,
            ),
        ).isFalse()
    }

    @Test
    fun `cooldown expiry is recovery, manual carrier-safe is not`() {
        val store = CarrierBlockStore(null)
        // No episode: nothing to auto-recover.
        assertThat(store.recoveryDue(now)).isFalse()
        store.recordUserSmsSentOk(now)
        assertThat(
            store.recoveryDue(now + CarrierBlockStore.RECOVERY_GRACE_MS),
        ).isFalse()

        val until = store.recordNotice(address, now)
        assertThat(store.recoveryDue(until - 1)).isFalse()
        assertThat(store.recoveryDue(until)).isTrue()
    }

    @Test
    fun `clearing the episode lifts pauses and stays recovered`() {
        val store = CarrierBlockStore(null)
        store.recordNotice(address, now)
        store.clearCarrierSafeEpisode(now + minute)
        assertThat(store.isAutomaticBlocked(now + minute)).isFalse()
        assertThat(store.isSignalBlocked(now + minute)).isFalse()
        assertThat(
            store.recoveryDue(now + CarrierBlockStore.AUTOMATIC_BLOCK_MS),
        ).isFalse()
        // A fresh notice starts a new episode.
        store.recordNotice(address, now + 2 * minute)
        assertThat(store.isAutomaticBlocked(now + 2 * minute)).isTrue()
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
        CarrierBlockStore(file).allowSignalsAfterExplicitOverride(now + minute)
        assertThat(CarrierBlockStore(file).isSignalBlocked(now + minute))
            .isFalse()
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

    @Test
    fun `recent notice outlives recovery for bulk-send warning`() {
        val store = CarrierBlockStore(null)
        assertThat(store.hadRecentNotice(now = now)).isFalse()
        store.recordNotice(address, now)
        assertThat(store.hadRecentNotice(now = now)).isTrue()
        // Recovery lifts the cooldown but not the warning:
        // a pack burst the next day re-tripped Kristin's line.
        store.clearCarrierSafeEpisode(now + minute)
        assertThat(store.isAutomaticBlocked(now + minute)).isFalse()
        assertThat(store.hadRecentNotice(now = now + 24 * 60 * minute)).isTrue()
        assertThat(
            store.hadRecentNotice(
                now = now + CarrierBlockStore.RECENT_NOTICE_WINDOW_MS,
            ),
        ).isTrue()
        assertThat(
            store.hadRecentNotice(
                now = now + CarrierBlockStore.RECENT_NOTICE_WINDOW_MS + 1,
            ),
        ).isFalse()
    }

    @Test
    fun `pack chunks reserve the slow bulk pacing slot`() = runTest {
        CarrierBlockStore.resetChunkPacingForTest()
        val clock = { now + currentTime }
        CarrierBlockStore.paceChunkSend(
            CarrierBlockStore.PACK_CHUNK_PACING_MS,
            clock,
        ).release()
        assertThat(currentTime).isEqualTo(0L)
        CarrierBlockStore.paceChunkSend(
            CarrierBlockStore.PACK_CHUNK_PACING_MS,
            clock,
        ).release()
        assertThat(currentTime)
            .isEqualTo(CarrierBlockStore.PACK_CHUNK_PACING_MS)
        assertThat(CarrierBlockStore.PACK_CHUNK_PACING_MS)
            .isGreaterThan(CarrierBlockStore.CHUNK_PACING_MS)
    }

    @Test
    fun `adaptive window starts at one and widens on slow callbacks`() =
        runTest {
            CarrierBlockStore.resetChunkPacingForTest()
            val clock = { now + currentTime }
            // Unmeasured carrier: one in flight until the
            // first completion measures the callback latency.
            assertThat(ChunkMmsGate.currentWindow()).isEqualTo(1)
            // Fast callback (100 ms): spacing dominates, so
            // the window stays 1 at no throughput cost.
            CarrierBlockStore.paceChunkSend(nowMs = clock)
                .bind(listOf(100L), now + currentTime)
            ChunkMmsGate.noteDispatchFinished(
                100L,
                now + currentTime + 100L,
            )
            assertThat(ChunkMmsGate.currentWindow()).isEqualTo(1)
            // Slow MMSC round trips widen the window so the
            // pipeline stays full: EMA 100 -> 670 -> 1069.
            CarrierBlockStore.paceChunkSend(nowMs = clock)
                .bind(listOf(101L), now + currentTime)
            ChunkMmsGate.noteDispatchFinished(
                101L,
                now + currentTime + 2_000L,
            )
            assertThat(ChunkMmsGate.currentWindow()).isEqualTo(2)
            CarrierBlockStore.paceChunkSend(nowMs = clock)
                .bind(listOf(102L), now + currentTime)
            ChunkMmsGate.noteDispatchFinished(
                102L,
                now + currentTime + 2_000L,
            )
            assertThat(ChunkMmsGate.currentWindow())
                .isEqualTo(CarrierBlockStore.IN_FLIGHT_CHUNK_WINDOW)
            // Fill the widened window: minimum spacing only.
            val permits = List(CarrierBlockStore.IN_FLIGHT_CHUNK_WINDOW) {
                CarrierBlockStore.paceChunkSend(nowMs = clock)
            }
            permits.forEachIndexed { index, permit ->
                permit.bind(listOf(200L + index), now + currentTime)
            }
            // Android reports one finished: the next chunk
            // goes after spacing alone, not a static slide.
            val before = currentTime
            ChunkMmsGate.noteDispatchFinished(
                200L,
                now + currentTime + 2_000L,
            )
            CarrierBlockStore.paceChunkSend(nowMs = clock)
                .bind(listOf(203L), now + currentTime)
            assertThat(currentTime - before).isAtMost(300L)
            // Window full again with no completion: the
            // timeout fallback refills it, never a stall.
            val fullAt = currentTime
            CarrierBlockStore.paceChunkSend(nowMs = clock).release()
            assertThat(currentTime - fullAt).isAtLeast(
                CarrierBlockStore.IN_FLIGHT_COMPLETION_TIMEOUT_MS - 1_000L,
            )
        }

    @Test
    fun `completion racing the bind still frees the slot`() = runTest {
        CarrierBlockStore.resetChunkPacingForTest()
        val clock = { now + currentTime }
        val permit = CarrierBlockStore.paceChunkSend(nowMs = clock)
        ChunkMmsGate.noteDispatchFinished(7L, now + currentTime)
        permit.bind(listOf(7L))
        assertThat(ChunkMmsGate.inFlightCount(now + currentTime))
            .isEqualTo(0)
    }

    @Test
    fun `client mode paces by spacing only`() = runTest {
        CarrierBlockStore.resetChunkPacingForTest()
        ChunkMmsGate.windowed = false
        val clock = { now + currentTime }
        // More acquires than the window, none completing:
        // spacing alone applies, no timeout stall.
        repeat(CarrierBlockStore.IN_FLIGHT_CHUNK_WINDOW + 2) {
            CarrierBlockStore.paceChunkSend(nowMs = clock)
                .bind(listOf(200L + it))
        }
        assertThat(currentTime).isEqualTo(1_200L)
        assertThat(ChunkMmsGate.inFlightCount(now + currentTime))
            .isEqualTo(0)
        CarrierBlockStore.resetChunkPacingForTest()
    }

    // Per-peer internal pacing (2026-12-11): media-key /
    // mutation fragments reserve cumulative slots per peer;
    // user sends are never delayed but internal traffic
    // yields after them; replaceable signals coalesce.
    // Each test uses its own address: the pacer is
    // process-wide by design.

    @Test
    fun `internal fragments are spaced per peer and globally`() = runTest {
        CarrierBlockStore.resetInternalPacingForTest()
        val peer = "+15550001111"
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isEqualTo(0L)
        // Second fragment same instant waits one interval
        // (plus jitter, so at least the base interval).
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isAtLeast(CarrierBlockStore.INTERNAL_PACING_MS)
        // A different peer still waits for the global slot
        // (2026-12-29 audit): aggregate fragment rate must
        // not scale with peer count.
        val before = currentTime
        CarrierBlockStore.paceInternalSend("+15550002222", now + before)
        assertThat(currentTime).isGreaterThan(before)
    }

    @Test
    fun `internal traffic yields after a user send`() = runTest {
        CarrierBlockStore.resetInternalPacingForTest()
        val peer = "+15550003333"
        CarrierBlockStore.noteUserSend(peer, now)
        CarrierBlockStore.paceInternalSend(peer, now)
        assertThat(currentTime).isEqualTo(CarrierBlockStore.INTERNAL_PACING_MS)
    }

    @Test
    fun `typing signals coalesce inside the window`() {
        CarrierBlockStore.resetInternalPacingForTest()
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
