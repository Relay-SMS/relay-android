/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.receiver

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Releases a `goAsync()` broadcast exactly once, and no later than
 * [timeoutMs] after [arm] — even when the receiver's processing is
 * still running.
 *
 * Why: Android ANRs a broadcast whose `PendingResult.finish()` has
 * not been called within ~10 s, regardless of which thread is busy.
 * The 2026-12-10 SMS_DELIVER ANR had an idle main thread and idle
 * workers at dump time: the receiver coroutine was suspended behind
 * Room/import/avatar-burst contention, so `finish()` in its
 * `finally` simply arrived too late. The same log's history held two
 * earlier DATA_SMS_RECEIVED ANRs of the same shape.
 *
 * The watchdog only releases the broadcast; it never cancels the
 * processing coroutine, so the message still lands (the system-inbox
 * row is written before the contended mirror/notification work, and
 * the sync sweep re-imports it if the process dies in between).
 * Finishing early in a cold background process does let Android
 * reclaim the process sooner — but past the deadline Android ANRs
 * and kills it anyway, so the guard is strictly the lesser risk.
 */
internal class PendingBroadcastGuard(
    private val label: String,
    private val finishAction: () -> Unit,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val finished = AtomicBoolean(false)

    /** Idempotent: the first caller (work or watchdog) wins. */
    fun finish() {
        if (finished.compareAndSet(false, true)) {
            runCatching { finishAction() }
        }
    }

    /**
     * Arms the watchdog on [dispatcher] (IO in production, so a
     * saturated Default pool cannot delay the release itself).
     */
    fun arm(scope: CoroutineScope, dispatcher: CoroutineDispatcher) {
        scope.launch(dispatcher) {
            delay(timeoutMs)
            if (!finished.get()) {
                Timber.w(
                    "%s: releasing broadcast after %d ms; processing continues",
                    label,
                    timeoutMs,
                )
                finish()
            }
        }
    }

    companion object {
        /** Comfortably inside Android's ~10 s broadcast deadline. */
        const val DEFAULT_TIMEOUT_MS = 7_000L
    }
}
