/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.mmsdownload

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Schema v61 — the automatic retry of one persisted MMS download
 * ([MmsDownloadRetryManager.retryAutomatically]).
 *
 * One work request per scheduled retry, tagged by pending-download id so
 * a manual retry, a success, or an expiry can cancel every scheduled
 * attempt for that MMS at once. The delay itself is the manager's
 * decision (5 minutes, then 30); this worker only waits for a connected
 * network and fires. A retry is a download only — it spends no SMS.
 */
@HiltWorker
class MmsDownloadRetryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val manager: MmsDownloadRetryManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val pendingId = inputData.getLong(KEY_PENDING_ID, NO_ID)
        if (pendingId == NO_ID) return Result.success()
        return try {
            manager.retryAutomatically(pendingId)
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // Bounded: a systematic failure must not wake the phone
            // forever. The row stays retryable by hand until expiry.
            Timber.w(t, "MMS download auto-retry failed")
            if (runAttemptCount < MAX_WORK_ATTEMPTS) Result.retry() else Result.success()
        }
    }

    companion object {
        private const val KEY_PENDING_ID = "pending_mms_download_id"
        private const val NO_ID = -1L
        private const val MAX_WORK_ATTEMPTS = 3

        /** Tag shared by every scheduled retry of one pending download. */
        fun tag(pendingId: Long): String = "mms_download_retry_$pendingId"

        fun schedule(context: Context, pendingId: Long, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<MmsDownloadRetryWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_PENDING_ID to pendingId))
                .addTag(tag(pendingId))
                .build()
            // Unique per (row, delay): scheduling the next retry from
            // inside the current one must not replace the running work.
            WorkManager.getInstance(context).enqueueUniqueWork(
                "${tag(pendingId)}_$delayMs",
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun cancel(context: Context, pendingId: Long) {
            WorkManager.getInstance(context).cancelAllWorkByTag(tag(pendingId))
        }
    }
}
