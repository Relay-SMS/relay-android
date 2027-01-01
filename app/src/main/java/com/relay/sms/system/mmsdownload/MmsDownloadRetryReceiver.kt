/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.mmsdownload

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.relay.sms.di.ApplicationScope
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Schema v61 — the "Retry download" action on the MMS download-failed
 * notification. Declared `exported=false` in the manifest: only our own
 * notification PendingIntent can reach it, and it carries nothing but the
 * pending-download row id. Like the other MMS receivers it resolves its
 * dependencies through an entry point instead of `@AndroidEntryPoint`
 * (silent Hilt injection failure at cold start, see MmsWapPushReceiver).
 */
class MmsDownloadRetryReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface RetryEntryPoint {
        fun mmsDownloadRetryManager(): MmsDownloadRetryManager

        @ApplicationScope
        fun applicationScope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RETRY_DOWNLOAD) return
        val pendingId = intent.getLongExtra(EXTRA_PENDING_ID, NO_ID)
        if (pendingId == NO_ID) return
        val entry = try {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                RetryEntryPoint::class.java,
            )
        } catch (t: Throwable) {
            Timber.e(t, "Hilt entry point resolution failed in MmsDownloadRetryReceiver")
            return
        }
        val pending = goAsync()
        entry.applicationScope().launch {
            try {
                entry.mmsDownloadRetryManager().retryManually(pendingId)
            } catch (t: Throwable) {
                Timber.w(t, "Manual MMS download retry failed")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_RETRY_DOWNLOAD: String =
            "com.relay.sms.action.MMS_DOWNLOAD_RETRY"
        const val EXTRA_PENDING_ID: String = "com.relay.sms.extra.PENDING_MMS_DOWNLOAD_ID"
        private const val NO_ID: Long = -1L
    }
}
