/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Bounded missing-avatar-chunk repair asks for one peer/avatar.
 *
 * The profile packet that ends a chunk burst can land before the
 * repair chunks it triggered. Previously that repeat packet was
 * refused for spacing and nothing asked again until the sender's
 * five-minute packet-only ack retry, so a lost repair burst left
 * the old avatar showing for minutes (2026-12-08 logs: profile
 * incomplete, five/six chunks missing, repair ask refused for
 * spacing after one ask). This scheduler keeps exactly one delayed
 * retry per peer/avatar, re-reads the missing indices when it
 * fires, and stops when the thumbnail completes. Asks remain
 * capped and spaced; scheduled attempts are capped separately so
 * a repeatedly refused radio send cannot loop forever.
 */
internal class AvatarChunkRepairScheduler(
    private val recorder: E2eFailureRecorder,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val maxRequests: Int = MAX_REQUESTS,
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val resetMs: Long = RESET_MS,
) {

    /** Callbacks captured for one incomplete avatar transfer. */
    internal class Attempt(
        val missing: () -> Pair<Int, List<Int>>?,
        val isComplete: suspend () -> Boolean,
        val send: (Pair<Int, List<Int>>) -> Boolean,
    )

    private class State(
        var asks: Int = 0,
        var lastAskAtMs: Long = 0L,
        var scheduledAttempts: Int = 0,
        var job: Job? = null,
        var attempt: Attempt? = null,
    )

    private val states = mutableMapOf<String, State>()

    /**
     * Records an incomplete profile and asks now when due.
     * Returns whether an ask was sent by this call. A delayed
     * retry is armed whenever another bounded ask remains.
     */
    fun observe(key: String, attempt: Attempt): Boolean {
        val missing = attempt.missing() ?: return false
        val reserved = synchronized(states) {
            val state = stateFor(key, attempt)
            reserveAskLocked(state).also { scheduleLocked(key, state) }
        }
        if (!reserved) return false
        val sent = attempt.send(missing)
        if (!sent) refundAsk(key)
        return sent
    }

    /** Cancels any delayed retry for [key] after completion/supersession. */
    fun cancel(key: String) {
        synchronized(states) {
            states.remove(key)?.job?.cancel()
        }
    }

    private fun stateFor(key: String, attempt: Attempt): State {
        val state = states.getOrPut(key) { State() }
        val now = nowMs()
        if (state.lastAskAtMs != 0L && now - state.lastAskAtMs >= resetMs) {
            state.asks = 0
            state.scheduledAttempts = 0
        }
        state.attempt = attempt
        return state
    }

    /** Caller holds [states]; radio send happens after reservation, outside the lock. */
    private fun reserveAskLocked(state: State): Boolean {
        val now = nowMs()
        if (state.asks >= maxRequests ||
            (state.lastAskAtMs != 0L && now - state.lastAskAtMs < minIntervalMs)
        ) {
            recorder.recordEvent(
                "avatar-repair-ask-refused",
                "Avatar repair ask refused; reason=" +
                    (if (state.asks >= maxRequests) "max-asks" else "spacing") +
                    "; asks=${state.asks}.",
            )
            return false
        }
        state.asks += 1
        state.lastAskAtMs = now
        return true
    }

    private fun refundAsk(key: String) {
        synchronized(states) {
            val state = states[key] ?: return
            // Refund the ask count, but keep the spacing stamp.
            // Scheduled-attempt cap prevents an endless
            // refund/retry cycle when every radio send refuses.
            state.asks = (state.asks - 1).coerceAtLeast(0)
        }
    }

    /** Caller holds [states]. */
    private fun scheduleLocked(key: String, state: State) {
        if (state.job?.isActive == true) return
        if (state.asks >= maxRequests || state.scheduledAttempts >= maxRequests) return
        val delayMs = (state.lastAskAtMs + minIntervalMs - nowMs()).coerceAtLeast(0L)
        recorder.recordEvent(
            "avatar-repair-retry-scheduled",
            "Avatar repair retry scheduled; delayMs=$delayMs; asks=${state.asks}.",
        )
        state.job = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            retry(key)
        }
    }

    private suspend fun retry(key: String) {
        val attempt = synchronized(states) {
            val state = states[key]
            state?.job = null
            if (state != null) state.scheduledAttempts += 1
            state?.attempt
        }
        val missing = if (attempt == null || attempt.isComplete()) {
            null
        } else {
            attempt.missing()
        }
        if (attempt == null || missing == null) {
            // Completed, superseded, or pruned: no bounded ask
            // can name missing indices for this transfer.
            cancel(key)
        } else {
            val reserved = synchronized(states) {
                val state = states[key]
                if (state == null) {
                    false
                } else {
                    reserveAskLocked(state).also { scheduleLocked(key, state) }
                }
            }
            if (reserved && !attempt.send(missing)) refundAsk(key)
        }
    }

    companion object {
        const val MAX_REQUESTS: Int = 3
        const val MIN_INTERVAL_MS: Long = 65_000L
        const val RESET_MS: Long = 10 * 60 * 1000L
    }
}
