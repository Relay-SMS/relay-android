/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.repository.ConversationEraser
import com.relay.sms.domain.otp.OtpCodeDetector
import com.relay.sms.domain.settings.VerificationCodeRetention
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Round 64 — the one-shot verification-code purge: one job per
 * incoming verification-code message, fired after the chosen
 * retention (15 min / 1 hour / 24 hours). The 12-hour
 * [TelephonySyncWorker] cadence cannot honour a 15-minute retention,
 * so the live-receive path ([com.relay.sms.system.receiver.SmsDeliverReceiver])
 * schedules this job when a code arrives; the 12-hour worker is the
 * backstop (imported codes, sent codes, and jobs lost to Doze or a
 * force-stop).
 *
 * `doWork` re-checks everything at fire time, because the world can
 * have moved since scheduling: the retention may have been set back
 * to Keep (the job is cancelled then, but this is the belt to those
 * braces), lengthened (a message younger than the CURRENT retention
 * is spared), the message may have been starred, or moved to the
 * Vault. "Delete" means the same as the category purge — the Relay
 * DB AND the system SMS store, via [ConversationEraser.eraseMessage].
 */
/**
 * Round 64 — the one-shot purge's fire-time decision, pure so it is
 * unit-testable without a Worker harness: Keep never purges, a starred
 * message never purges, a Vault message never purges, a message
 * younger than the CURRENT retention never purges (a lengthened
 * retention spares it), and a body that is no longer a verification
 * code never purges.
 */
internal fun shouldPurgeVerificationCode(
    body: String,
    date: Long,
    starred: Boolean,
    inVault: Boolean,
    retention: VerificationCodeRetention,
    now: Long,
): Boolean {
    val retentionMs = retention.durationMs ?: return false
    if (starred || inVault) return false
    if (now - date < retentionMs) return false
    return OtpCodeDetector.detect(body) != null
}

@HiltWorker
class VerificationCodePurgeWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val settings: SettingsRepository,
    private val messageDao: MessageDao,
    private val eraser: ConversationEraser,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val messageId = inputData.getLong(KEY_MESSAGE_ID, -1L)
        if (messageId <= 0L) return Result.success()
        val retention = settings.flow.first().sending.verificationCodeRetention
        val row = messageDao.findById(messageId) ?: return Result.success()
        val inVault = messageDao.isConversationInVault(row.conversationId) == true
        if (!shouldPurgeVerificationCode(
                body = row.body,
                date = row.date,
                starred = row.starred,
                inVault = inVault,
                retention = retention,
                now = System.currentTimeMillis(),
            )
        ) {
            return Result.success()
        }
        eraser.eraseMessage(messageId)
        Timber.i("Verification-code purge: message %d erased after %s", messageId, retention.name)
        return Result.success()
    }

    companion object {
        private const val KEY_MESSAGE_ID = "message_id"
        private const val TAG = "verification_code_purge"

        /**
         * Schedules the purge of one message after [delayMs]. One
         * unique job per message id — re-scheduling replaces the old
         * job (e.g. a retention change re-arms it).
         */
        fun enqueue(context: Context, messageId: Long, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<VerificationCodePurgeWorker>()
                .setInputData(workDataOf(KEY_MESSAGE_ID to messageId))
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "$TAG-$messageId",
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        /** Cancels every pending verification-code purge (Keep chosen). */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
        }
    }
}
