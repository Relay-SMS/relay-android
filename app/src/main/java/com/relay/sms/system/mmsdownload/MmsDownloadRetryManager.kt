/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.mmsdownload

import android.content.Context
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.PendingMmsDownloadDao
import com.relay.sms.data.local.db.entity.PendingMmsDownloadEntity
import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import com.relay.sms.data.mms.MmsDownloadRetryPolicy
import com.relay.sms.data.mms.MmsDownloader
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.system.notifications.MmsFailureNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schema v61 — owns the life of a persisted MMS download: registered
 * before the first attempt, retried automatically at most
 * [MmsDownloadRetryPolicy.MAX_AUTO_RETRIES] times with backoff, retryable
 * by hand until the carrier expiry, deleted on success or expiry.
 *
 * Before this, a failed download discarded the carrier URL with the
 * WAP-push notification and the MMS was simply gone. Now the row in
 * `pending_mms_downloads` (SQLCipher) is the one place the URL lives; it
 * is never logged. A retry is a download only and spends no SMS.
 *
 * Hub-only: this runs on the phone that holds the SIM. A linked
 * tablet/client never downloads; it sees the message after a successful
 * download through the ordinary sync. Blocked senders are dropped by the
 * WAP-push receiver before anything reaches this manager, and the
 * failure/expired notifications go through [MmsFailureNotifier], which
 * applies the same vault/decoy/preview policy as every other MMS
 * notification.
 *
 * Every transition runs under one mutex: a WAP-push repeat, the
 * automatic-retry worker, a notification tap, and a download result can
 * all race for the same row, and exactly one of them may start an
 * attempt.
 */
@Singleton
class MmsDownloadRetryManager @Inject constructor(
    private val dao: PendingMmsDownloadDao,
    private val downloader: MmsDownloader,
    private val failureNotifier: MmsFailureNotifier,
    private val recorder: E2eFailureRecorder,
    @ApplicationContext private val context: Context,
) {
    // Test seams: scheduling/cancelling WorkManager work and the clock.
    // Production uses the worker companion and the wall clock.
    internal var scheduleAutoRetry: (pendingId: Long, delayMs: Long) -> Unit =
        { id, delay -> MmsDownloadRetryWorker.schedule(context, id, delay) }
    internal var cancelAutoRetry: (pendingId: Long) -> Unit =
        { id -> MmsDownloadRetryWorker.cancel(context, id) }
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private val mutex = Mutex()

    /** Every live pending download, oldest first (the bubble matcher). */
    fun observePending(): Flow<List<PendingMmsDownloadEntity>> = dao.observeAll()

    /**
     * A WAP push announced an MMS: persist it, then start the first
     * attempt. A repeat push for an MMS already downloading starts
     * nothing; a repeat after a failure retries with the fresh carrier
     * URL. If persisting itself fails (database unavailable), the
     * download still goes out unpersisted — losing retry must never
     * lose the MMS itself.
     */
    suspend fun onWapPush(
        contentLocation: String,
        transactionId: String?,
        sender: String?,
        subId: Int?,
        expiryEpochSeconds: Long,
    ) {
        val started = runCatching {
            mutex.withLock {
                registerAndStart(contentLocation, transactionId, sender, subId, expiryEpochSeconds)
            }
        }
        if (started.isFailure) {
            Timber.w(started.exceptionOrNull(), "Persisting pending MMS download failed")
            downloader.download(contentLocation, transactionId, sender, subId)
        }
    }

    /**
     * The OS reported a download result of failure for [pendingId]
     * (null when the attempt had no persisted row — the pre-v61 path,
     * which still notifies). Marks the row, schedules the next
     * automatic retry when one is left, and posts the failure
     * notification with its Retry action. Past expiry the row is
     * deleted and the notification says the MMS is no longer available
     * from the carrier, with no retry offered.
     */
    suspend fun onDownloadFailed(pendingId: Long?, senderHint: String?, resultClass: String = "unknown") {
        // Local diagnostics only (error log): result class and attempt
        // count, never the sender, content location, or any token.
        recorder.recordEvent("mms-download-failed", "result=$resultClass persisted=${pendingId != null}")
        if (pendingId == null) {
            failureNotifier.notifyFailure(
                reason = MmsFailureNotifier.Reason.DOWNLOAD_FAILED,
                senderAddress = senderHint,
            )
            return
        }
        mutex.withLock {
            val row = dao.byId(pendingId)
            if (row == null) {
                failureNotifier.notifyFailure(
                    reason = MmsFailureNotifier.Reason.DOWNLOAD_FAILED,
                    senderAddress = senderHint,
                )
                return@withLock
            }
            handleFailure(row)
        }
    }

    /**
     * A download produced a readable MMS body: the row has done its
     * job. Deletes it, cancels any scheduled retry, and dismisses the
     * failure notification. The message itself is written by the
     * existing received-MMS path, into its exact thread or group.
     */
    suspend fun onDownloadSucceeded(pendingId: Long?, senderHint: String?) {
        recorder.recordEvent("mms-download-succeeded", "persisted=${pendingId != null}")
        if (pendingId == null) return
        mutex.withLock {
            val row = dao.byId(pendingId)
            dao.deleteById(pendingId)
            cancelAutoRetry(pendingId)
            failureNotifier.dismissFailure(senderHint ?: row?.sender)
        }
    }

    /**
     * The user tapped Retry (notification action or bubble): always
     * allowed until expiry, however many attempts already ran. Returns
     * false when there is nothing to retry — row gone, attempt already
     * in flight, or past expiry (which deletes the row and posts the
     * truthful expired notification instead).
     */
    suspend fun retryManually(pendingId: Long): Boolean = mutex.withLock {
        val row = dao.byId(pendingId) ?: return@withLock false
        val now = nowMs()
        if (MmsDownloadRetryPolicy.isExpired(row.expiryAt, now)) {
            expire(row, notify = true)
            return@withLock false
        }
        if (!MmsDownloadRetryPolicy.canManualRetry(row.state, row.expiryAt, now, row.updatedAt)) {
            return@withLock false
        }
        cancelAutoRetry(pendingId)
        startAttempt(row, trigger = "manual")
        true
    }

    /**
     * The scheduled automatic retry fired. Bounded by the policy: a row
     * whose automatic attempts are spent, already downloading, gone, or
     * expired starts nothing (expiry still deletes and notifies).
     */
    suspend fun retryAutomatically(pendingId: Long): Boolean = mutex.withLock {
        val row = dao.byId(pendingId) ?: return@withLock false
        val now = nowMs()
        if (MmsDownloadRetryPolicy.isExpired(row.expiryAt, now)) {
            expire(row, notify = true)
            return@withLock false
        }
        val downloadingFresh = row.state == PendingMmsDownloadState.DOWNLOADING &&
            !MmsDownloadRetryPolicy.isStaleDownloading(row.state, row.updatedAt, now)
        if (downloadingFresh ||
            !MmsDownloadRetryPolicy.canAutoRetry(row.attempts, row.expiryAt, now)
        ) {
            return@withLock false
        }
        startAttempt(row, trigger = "automatic")
        true
    }

    /**
     * Deletes a row past its carrier expiry. [notify] posts the expired
     * notification; the bubble matcher expires silently because it is
     * already showing the truthful wording in place.
     */
    suspend fun expire(pendingId: Long, notify: Boolean) {
        mutex.withLock {
            dao.byId(pendingId)?.let { expire(it, notify) }
        }
    }

    private suspend fun registerAndStart(
        contentLocation: String,
        transactionId: String?,
        sender: String?,
        subId: Int?,
        expiryEpochSeconds: Long,
    ) {
        val now = nowMs()
        sweepExpired(now)
        val expiryAt = MmsDownloadRetryPolicy.resolveExpiryMs(expiryEpochSeconds, now)
        val dedupeKey = MmsDownloadRetryPolicy.dedupeKey(transactionId, contentLocation, subId)
        val existing = dao.byDedupeKey(dedupeKey)
        if (existing != null) {
            when (
                MmsDownloadRetryPolicy.registration(existing.state, existing.expiryAt, now, existing.updatedAt)
            ) {
                MmsDownloadRetryPolicy.Registration.ALREADY_IN_FLIGHT -> {
                    Timber.i("MMS download already in flight; repeat WAP push ignored")
                    return
                }
                MmsDownloadRetryPolicy.Registration.REPLACE_EXPIRED -> {
                    dao.deleteById(existing.id)
                    cancelAutoRetry(existing.id)
                }
                MmsDownloadRetryPolicy.Registration.START -> {
                    dao.updateTarget(existing.id, contentLocation, expiryAt, now)
                    cancelAutoRetry(existing.id)
                    startAttempt(
                        existing.copy(contentLocation = contentLocation, expiryAt = expiryAt),
                        trigger = "repeat-push",
                    )
                    return
                }
            }
        }
        val id = dao.insert(
            PendingMmsDownloadEntity(
                dedupeKey = dedupeKey,
                contentLocation = contentLocation,
                transactionId = transactionId,
                sender = sender,
                subId = subId,
                expiryAt = expiryAt,
                attempts = 0,
                state = PendingMmsDownloadState.PENDING,
                createdAt = now,
                updatedAt = now,
            ),
        )
        check(id > 0) { "pending MMS download insert was ignored" }
        startAttempt(checkNotNull(dao.byId(id)))
    }

    /** Rows that expired while nothing was looking: delete + tell the user. */
    private suspend fun sweepExpired(now: Long) {
        dao.expired(now).forEach { expire(it, notify = true) }
    }

    private suspend fun expire(row: PendingMmsDownloadEntity, notify: Boolean) {
        recorder.recordEvent(
            "mms-download-expired",
            "attempts=${row.attempts} notified=$notify",
        )
        dao.deleteById(row.id)
        cancelAutoRetry(row.id)
        if (notify) {
            failureNotifier.notifyFailure(
                reason = MmsFailureNotifier.Reason.EXPIRED,
                senderAddress = row.sender,
            )
        }
    }

    /**
     * Marks the attempt started (attempts + 1, DOWNLOADING) BEFORE the
     * download is triggered, then triggers it. A synchronous refusal
     * from the downloader is a failed attempt like any other.
     */
    private suspend fun startAttempt(row: PendingMmsDownloadEntity, trigger: String = "first") {
        val attempts = row.attempts + 1
        recorder.recordEvent(
            if (attempts > 1) "mms-download-retry" else "mms-download-attempt",
            "attempt=$attempts trigger=$trigger",
        )
        dao.updateState(row.id, PendingMmsDownloadState.DOWNLOADING, attempts, nowMs())
        val outcome = downloader.download(
            contentLocation = row.contentLocation,
            transactionId = row.transactionId,
            senderAddress = row.sender,
            subId = row.subId,
            pendingId = row.id,
        )
        if (outcome is Outcome.Failure) {
            recorder.recordEvent(
                "mms-download-failed",
                "result=sync-refused attempt=$attempts",
            )
            handleFailure(row.copy(attempts = attempts, state = PendingMmsDownloadState.DOWNLOADING))
        }
    }

    private suspend fun handleFailure(row: PendingMmsDownloadEntity) {
        val now = nowMs()
        if (MmsDownloadRetryPolicy.isExpired(row.expiryAt, now)) {
            expire(row, notify = true)
            return
        }
        val delay = MmsDownloadRetryPolicy.autoRetryDelayMs(row.attempts)
        if (delay != null) {
            dao.updateState(row.id, PendingMmsDownloadState.PENDING, row.attempts, now)
            // Wake at the expiry at the latest, so the expired
            // notification is timely even when the carrier window is
            // shorter than the backoff.
            scheduleAutoRetry(row.id, minOf(delay, row.expiryAt - now))
        } else {
            dao.updateState(row.id, PendingMmsDownloadState.FAILED, row.attempts, now)
            // No automatic retry is left, but wake once at the carrier
            // expiry so the row is deleted and the truthful expired
            // notification posted even if the user never taps Retry.
            // retryAutomatically at/past expiry expires; it downloads
            // nothing. A manual retry cancels this wake first.
            scheduleAutoRetry(row.id, row.expiryAt - now)
        }
        failureNotifier.notifyFailure(
            reason = MmsFailureNotifier.Reason.DOWNLOAD_FAILED,
            senderAddress = row.sender,
            pendingId = row.id,
        )
    }
}
