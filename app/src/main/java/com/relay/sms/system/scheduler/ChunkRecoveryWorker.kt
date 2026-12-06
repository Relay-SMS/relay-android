/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.relay.sms.e2e.ChunkRecoveryScanner
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Automatic HD/sticker chunk recovery while no thread is open.
 *
 * A chain of one-time checks, five minutes apart, that exists
 * only while an incomplete incoming transfer does: each run
 * scans once and appends the next check only if the scan still
 * found an incomplete transfer (stalled or still progressing);
 * when none remain, nothing is scheduled and the chain stops.
 * WorkManager's periodic work cannot do this — its minimum
 * interval is 15 minutes and it would scan forever — so the
 * chain is kicked when a chunk of an incomplete transfer
 * arrives (see ChunkNotificationGate) and once shortly after
 * each cold start, which also picks up a transfer left stuck
 * by an upgrade, a reboot or a force-stop (WorkManager does
 * not run after a force-stop until the app is reopened; the
 * cold-start kick is what restarts recovery then).
 *
 * Battery: one bounded database scan per check, no network
 * requirement (the request itself travels by SMS / the device
 * link), no foreground service and no exact alarm, and the
 * chain stops as soon as every transfer completes. Doze may
 * defer a check to a maintenance window, so five minutes is
 * the requested cadence, not a guarantee. The scan cadence is
 * not the request cadence: [com.relay.sms.e2e.ChunkRecoveryManager]
 * still gates every missing-chunk request on its three-minute
 * stall threshold and per-transfer backoff.
 *
 * Duplicate chains cannot form: external kicks use
 * [ExistingWorkPolicy.KEEP] against the one unique name, so a
 * kick while a check is pending or running is dropped (the
 * pending check, or the running check's own next link, covers
 * it), and a run appends its successor with
 * [ExistingWorkPolicy.APPEND_OR_REPLACE] so the next link
 * waits for this run to finish instead of replacing it.
 */
@HiltWorker
class ChunkRecoveryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val scanner: ChunkRecoveryScanner,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        val result = scanner.scan()
        if (result.incompleteTransfers > 0) {
            scheduleNext(applicationContext)
        }
        Result.success()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        // A transient scan failure must not silently stop the
        // chain while a transfer may still be incomplete, but
        // a permanent failure must not retry forever either:
        // bounded retries, then stop until the next kick (chunk
        // arrival or cold start) starts a fresh chain.
        Timber.w(t, "Chunk recovery scan failed")
        if (runAttemptCount < MAX_SCAN_ATTEMPTS - 1) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_NAME = "chunk_recovery_check"

        /** The 15-minute periodic work this chain replaced. */
        const val LEGACY_PERIODIC_NAME = "chunk_recovery_periodic"

        /** Minutes between checks while a transfer is incomplete. */
        const val CHECK_INTERVAL_MINUTES: Long = 5L

        private const val FIRST_CHECK_DELAY_MINUTES: Long = 1L
        private const val MAX_SCAN_ATTEMPTS: Int = 3
        private const val RETRY_BACKOFF_MINUTES: Long = 1L

        /**
         * Cold-start kick: cancels the legacy periodic scan an
         * older build may have left scheduled, then queues one
         * check shortly after start so an already-stuck transfer
         * is picked up without waiting for a chunk to arrive.
         * If that check finds nothing incomplete, no chain forms.
         */
        fun scheduleInitial(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(LEGACY_PERIODIC_NAME)
            scheduleCheck(context, FIRST_CHECK_DELAY_MINUTES)
        }

        /**
         * Kicks the check chain (a chunk of an incomplete
         * transfer just arrived). KEEP: if a check is already
         * pending or running this is a no-op, so chunk arrivals
         * can never stack up duplicate chains.
         */
        fun scheduleCheck(
            context: Context,
            delayMinutes: Long = CHECK_INTERVAL_MINUTES,
        ) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.KEEP,
                checkRequest(delayMinutes),
            )
        }

        /** Appends the next link of the chain, five minutes out. */
        private fun scheduleNext(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                checkRequest(CHECK_INTERVAL_MINUTES),
            )
        }

        private fun checkRequest(delayMinutes: Long): OneTimeWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                .setRequiresBatteryNotLow(true)
                .build()
            return OneTimeWorkRequestBuilder<ChunkRecoveryWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    RETRY_BACKOFF_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()
        }
    }
}
