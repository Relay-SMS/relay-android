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
import com.relay.sms.e2e.AutoProbeSweep
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Drives the saved-contacts auto-probe sweep ([AutoProbeSweep]) as
 * a chain of one-time checks, like the chunk-recovery chain: each
 * run probes at most one contact and appends the next link only
 * while the sweep asks for one (stagger between probes, a day
 * before rechecking an all-gated set). When discovery is off, the
 * device is a linked client, or no recent saved contact remains,
 * nothing is scheduled and the chain stops.
 *
 * Kicked when the discovery toggle turns on and once shortly
 * after each cold start (which also restarts the chain after an
 * upgrade, reboot, or force-stop). External kicks use
 * [ExistingWorkPolicy.KEEP] against the one unique name, so
 * duplicate chains cannot form; a run appends its successor with
 * [ExistingWorkPolicy.APPEND_OR_REPLACE].
 *
 * Battery: one bounded scan per link, no network requirement
 * (probes travel by SMS), no foreground service, no exact alarm.
 * Doze may defer a link, which only slows the stagger.
 */
@HiltWorker
class AutoProbeSweepWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val sweep: AutoProbeSweep,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        when (val outcome = sweep.runOnce()) {
            is AutoProbeSweep.Outcome.Next ->
                scheduleNext(applicationContext, outcome.delayMinutes)
            AutoProbeSweep.Outcome.Done -> Unit
        }
        Result.success()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Timber.w(t, "Auto-probe sweep failed")
        if (runAttemptCount < MAX_ATTEMPTS - 1) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_NAME = "auto_probe_sweep"

        private const val FIRST_DELAY_MINUTES: Long = 1L
        private const val MAX_ATTEMPTS: Int = 3
        private const val RETRY_BACKOFF_MINUTES: Long = 5L

        /**
         * Kicks the sweep chain (toggle turned on, cold start).
         * KEEP: a pending or running link already covers it. The
         * sweep itself checks the toggle and mode, so kicking
         * while discovery is off costs one settings read.
         */
        fun scheduleInitial(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.KEEP,
                sweepRequest(FIRST_DELAY_MINUTES),
            )
        }

        /** Appends the next link of the chain. */
        private fun scheduleNext(context: Context, delayMinutes: Long) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                sweepRequest(delayMinutes),
            )
        }

        private fun sweepRequest(delayMinutes: Long): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<AutoProbeSweepWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build(),
                )
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    RETRY_BACKOFF_MINUTES,
                    TimeUnit.MINUTES,
                )
                .build()
    }
}
