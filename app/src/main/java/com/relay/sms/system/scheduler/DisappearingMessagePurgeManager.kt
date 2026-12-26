/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.relay.sms.domain.repository.ConversationRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Disappearing messages — owns the ONE unique purge job.
 *
 * [refreshSchedule] reads the soonest stored expiry and arms a
 * one-shot [DisappearingMessagePurgeWorker] for it (REPLACE, so
 * a sooner expiry always wins over a later arm), or cancels the
 * job when nothing is scheduled to disappear. [enqueueSweep]
 * runs a sweep now — the startup and 12-hour backstop entry —
 * and the worker itself calls [refreshSchedule] after sweeping,
 * so the chain is self-sustaining once started.
 *
 * Callers that create a NEW expiry sooner than the armed one
 * (a timer just set, an incoming message just read under a
 * short timer) should call [refreshSchedule] after the write;
 * without that call the message still deletes, at the
 * previously armed sweep, startup, or the 12-hour backstop —
 * late, never never.
 */
@Singleton
class DisappearingMessagePurgeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ConversationRepository,
) {

    /** Arms (or cancels) the unique purge job from the soonest stored expiry. */
    suspend fun refreshSchedule() {
        val next = runCatching { repository.nextDisappearingExpiryMs() }
            .onFailure { Timber.w(it, "Disappearing purge: next-expiry read failed") }
            .getOrNull()
        if (next == null) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
            return
        }
        val delayMs = (next - System.currentTimeMillis()).coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<DisappearingMessagePurgeWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    /** Runs a sweep now (which then re-arms for the next expiry). */
    fun enqueueSweep() {
        val request = OneTimeWorkRequestBuilder<DisappearingMessagePurgeWorker>()
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    companion object {
        const val UNIQUE_NAME: String = "disappearing_message_purge"
        private const val TAG: String = "disappearing_message_purge"
    }
}
