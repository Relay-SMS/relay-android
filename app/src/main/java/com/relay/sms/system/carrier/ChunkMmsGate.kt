/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import kotlinx.coroutines.delay

/**
 * Dynamic in-flight window for chunk MMS dispatch
 * (Kristin, 2026-12-16), replacing the static
 * "3 handed off per 3 seconds" slide.
 *
 * The signal Android actually gives us: the `sentIntent`
 * PendingIntent passed to
 * `SmsManager.sendMultimediaMessage` fires once per MMS
 * when Android's MMS service finishes the dispatch —
 * `RESULT_OK` with the carrier's m-send-conf verdict in
 * `SmsManager.EXTRA_MMS_DATA` (carrier acceptance, already
 * parsed by MmsSentReceiver), or a failure result code.
 * That is the moment a chunk stops being "in Android's
 * queue" and becomes unrecallable-but-done, so it is the
 * moment its window slot can refill. There is no finer
 * progress signal: MmsManager exposes no queue state, the
 * `content://mms` outbox row only flips when our own
 * receiver promotes it, and MMS delivery reports report
 * the RECIPIENT's receipt — far too late to pace dispatch.
 *
 * Semantics: at most [MAX_WINDOW] chunk MMS are handed to
 * Android and not yet reported finished, process-wide
 * across every transfer (HD media, single sticker, pack,
 * resends, linked-device hub sends), on top of the
 * caller's minimum spacing (300 ms HD / 2 s pack) between
 * hand-offs so a fast carrier cannot turn completions
 * into a burst faster than the original pacing. Android's
 * MMS queue is largely serial, so refilling on completion
 * keeps its pipeline full without handing it the whole
 * transfer: cancel still stops everything not yet handed
 * off, which is most of a large transfer.
 *
 * Adaptive window (Kristin, 2026-12-16): why not one at
 * a time? When the callback is fast, one at a time costs
 * nothing — the 300 ms minimum spacing is the binding
 * constraint — and cancel precision is perfect (at most
 * one chunk unrecallable). But the callback latency is
 * the full MMSC round trip, typically seconds, and
 * Android's MMS dispatch is largely serial: a fixed
 * window of 1 would serialize a 64-chunk video on that
 * round trip (64 x ~2 s), while a window of 3 keeps the
 * pipeline full at the same carrier rate (spacing still
 * caps hand-offs). So the window adapts to the measured
 * callback latency (EMA of bind-to-finished): fast
 * callback -> 1, slow callback -> up to [MAX_WINDOW].
 * It starts at 1 until the first completion measures the
 * carrier, then widens only as the measured latency earns
 * it. Progress feel follows Android's acceptance
 * either way; the window only decides how far ahead of
 * it Relay hands chunks over.
 *
 * Fallback: a slot whose completion never arrives (lost
 * broadcast, Doze-throttled receiver, Android retrying
 * for minutes) expires after [COMPLETION_TIMEOUT_MS] and
 * the window refills on that timer instead — pacing
 * degrades to at most [WINDOW] extra hand-offs per
 * timeout, never a stall and never a burst. A completion
 * that arrives after its slot expired is a no-op.
 *
 * Client mode (linked tablet): this device never
 * dispatches MMS — the hub does, and the hub's gate is
 * authoritative — so [windowed] is off there and acquire
 * is minimum-spacing only. Counting a client permit
 * would stall the loop until the timeout, because no
 * MMS sent result ever fires on the linked device.
 *
 * A permit is bound to the dispatched message ids once
 * the send call returns them (one id for a group MMS,
 * several for per-recipient group echo); the slot frees
 * when every bound id has reported finished. A completion
 * racing ahead of the bind is remembered briefly so the
 * bind still frees the slot. Dispatch failure or a
 * cancel after acquiring releases the permit at once.
 */
object ChunkMmsGate {

    /** Widest adaptive window (slow MMSC round trip). */
    const val MAX_WINDOW: Int = 3

    /** Window before the first completion measures the carrier. */
    const val INITIAL_WINDOW: Int = 1

    /** Back-compat name: the window ceiling. */
    const val WINDOW: Int = MAX_WINDOW

    // Callback-latency EMA thresholds for widening. At or
    // under FAST the 300 ms spacing dominates, so 1 in
    // flight loses no throughput; each step up roughly
    // covers one more spacing interval of round trip.
    private const val FAST_CALLBACK_MS: Long = 400L
    private const val MEDIUM_CALLBACK_MS: Long = 800L

    /**
     * Lost-callback fallback: a slot this old stops counting
     * against the window even if Android never reported.
     */
    const val COMPLETION_TIMEOUT_MS: Long = 45_000L

    // Poll cadence while waiting for a slot. Completions are
    // broadcast-driven; the waiter re-checks at most this
    // often, so refill latency after a completion is bounded
    // by it (plus the minimum-spacing slot).
    private const val POLL_MS: Long = 100L

    private const val MAX_FINISHED_BEFORE_BIND: Int = 512

    // Spacing-only permit (client mode): never in [permits],
    // so bind/release are no-ops.
    private const val CLIENT_PERMIT_ID: Long = -1L

    /**
     * False in client mode (set from settings at app
     * start): spacing only, no window counting.
     */
    @Volatile
    var windowed: Boolean = true

    private val lock = Any()
    private var nextPermitId = 0L
    private var nextHandOffSlotMs = 0L

    // EMA of bind-to-finished callback latency; null until
    // the first completion measures this carrier. Guarded
    // by [lock].
    private var callbackLatencyEmaMs: Long? = null

    // Live permits by id. Guarded by [lock].
    private val permits = mutableMapOf<Long, PermitState>()

    // Message ids that reported finished before any permit
    // bound them (completion racing the bind), with the
    // report time so stale entries prune. Guarded by [lock].
    private val finishedBeforeBindMs = mutableMapOf<Long, Long>()

    private class PermitState(
        val acquiredAtMs: Long,
        val boundMessageIds: MutableSet<Long> = mutableSetOf(),
        var bound: Boolean = false,
        var boundAtMs: Long = acquiredAtMs,
    )

    /** One window slot. Bind it, or release it, exactly once. */
    class Permit internal constructor(private val id: Long) {

        /**
         * Ties this slot to the dispatched message ids; it
         * frees when all of them report finished. An empty
         * list (nothing was dispatched) releases at once.
         */
        fun bind(
            messageIds: Collection<Long>,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            synchronized(lock) {
                val state = permits[id] ?: return
                if (messageIds.isEmpty()) {
                    permits.remove(id)
                    return
                }
                state.bound = true
                state.boundAtMs = nowMs
                state.boundMessageIds.addAll(messageIds)
                // Completions that raced ahead of the bind.
                state.boundMessageIds.removeAll(finishedBeforeBindMs.keys)
                if (state.boundMessageIds.isEmpty()) permits.remove(id)
            }
        }

        /** Frees the slot without dispatching (cancel/failure). */
        fun release() {
            synchronized(lock) { permits.remove(id) }
        }
    }

    /**
     * Waits for a window slot and the minimum-spacing slot,
     * then returns the permit. The wait is a cancellable
     * delay; callers recheck their cancel tombstone after
     * it and [Permit.release] if they no longer dispatch.
     */
    suspend fun acquire(
        intervalMs: Long,
        nowMs: () -> Long = System::currentTimeMillis,
    ): Permit {
        while (true) {
            val waitMs = synchronized(lock) {
                val now = nowMs()
                pruneLocked(now)
                if (now >= nextHandOffSlotMs &&
                    (!windowed || permits.size < windowLocked())
                ) {
                    nextHandOffSlotMs = now + intervalMs
                    if (!windowed) return Permit(CLIENT_PERMIT_ID)
                    val id = ++nextPermitId
                    permits[id] = PermitState(acquiredAtMs = now)
                    return Permit(id)
                }
                val spacingWait = (nextHandOffSlotMs - now).coerceAtLeast(0L)
                // Spacing is a plain timer: sleep it out. A full
                // window frees on a completion broadcast (or the
                // timeout prune), so poll for that instead.
                if (spacingWait > 0L) spacingWait else POLL_MS
            }
            delay(waitMs)
        }
    }

    /**
     * Android reported this MMS dispatch finished (sent or
     * failed — either way it left Android's queue). Called
     * by MmsSentReceiver after its stale-broadcast guard, so
     * a late result for a superseded attempt cannot free the
     * retry's slot.
     */
    fun noteDispatchFinished(
        localMessageId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (localMessageId < 0L) return
        synchronized(lock) {
            pruneLocked(nowMs)
            var matched = false
            val iterator = permits.entries.iterator()
            while (iterator.hasNext()) {
                val state = iterator.next().value
                if (state.bound && state.boundMessageIds.remove(localMessageId)) {
                    matched = true
                    if (state.boundMessageIds.isEmpty()) {
                        noteLatencyLocked(nowMs - state.boundAtMs)
                        iterator.remove()
                    }
                }
            }
            if (!matched) {
                // Non-chunk MMS completions land here too; cap
                // the memory so a process that never sends a
                // chunk does not accumulate ids forever.
                if (finishedBeforeBindMs.size >= MAX_FINISHED_BEFORE_BIND) {
                    finishedBeforeBindMs.clear()
                }
                finishedBeforeBindMs[localMessageId] = nowMs
            }
        }
    }

    /** Current adaptive window, for diagnostics/tests. */
    internal fun currentWindow(): Int = synchronized(lock) { windowLocked() }

    /** Measured callback-latency EMA, for diagnostics/tests. */
    internal fun callbackLatencyEmaMs(): Long? =
        synchronized(lock) { callbackLatencyEmaMs }

    private fun windowLocked(): Int {
        val ema = callbackLatencyEmaMs ?: return INITIAL_WINDOW
        return when {
            ema <= FAST_CALLBACK_MS -> 1
            ema <= MEDIUM_CALLBACK_MS -> 2
            else -> MAX_WINDOW
        }
    }

    private fun noteLatencyLocked(sampleMs: Long) {
        if (sampleMs < 0L) return
        val prev = callbackLatencyEmaMs
        callbackLatencyEmaMs = if (prev == null) {
            sampleMs
        } else {
            // EMA alpha 0.3: reacts within a few chunks,
            // ignores one slow outlier.
            prev + (sampleMs - prev) * 3 / 10
        }
    }

    /** Live in-flight count, for diagnostics/tests. */
    internal fun inFlightCount(nowMs: Long = System.currentTimeMillis()): Int =
        synchronized(lock) {
            pruneLocked(nowMs)
            permits.size
        }

    /** Test-only: the gate is process-wide static state. */
    internal fun resetForTest() {
        synchronized(lock) {
            permits.clear()
            finishedBeforeBindMs.clear()
            nextHandOffSlotMs = 0L
            nextPermitId = 0L
            callbackLatencyEmaMs = null
            windowed = true
        }
    }

    private fun pruneLocked(now: Long) {
        permits.entries.removeAll {
            now - it.value.acquiredAtMs >= COMPLETION_TIMEOUT_MS
        }
        finishedBeforeBindMs.entries.removeAll {
            now - it.value >= COMPLETION_TIMEOUT_MS
        }
    }
}
