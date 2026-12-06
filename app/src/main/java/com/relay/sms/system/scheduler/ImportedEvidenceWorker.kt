/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eProbeManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Auto-connect for invite-link / first-text-marker evidence found
 * during SMS import (Kristin, 2026-12-03): a few minutes after the
 * import batch lands, each evidence sender gets a blank
 * conversation if none exists (so the connection has a thread to
 * land in and the activation popup has somewhere to point) and an
 * evidence probe ([E2eProbeManager.probeForEvidence] — discovery
 * toggle and probe budget do not gate proven-Relay evidence; the
 * blocked, invalid-address, already-ENCRYPTED, and
 * one-per-day-throttle gates still do). The activation popup
 * itself is the existing one, fired when the bundle establishes
 * the session.
 *
 * Hub only: a linked device never probes. No network requirement
 * (the probe travels by SMS), no foreground service, no exact
 * alarm — Doze may defer the few minutes, which is fine.
 */
@HiltWorker
class ImportedEvidenceWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val mirror: ConversationMirror,
    private val probeManager: E2eProbeManager,
    private val blockedRepo: BlockedNumberRepository,
    private val settings: AppSettingsSource,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        val addresses = inputData.getStringArray(KEY_ADDRESSES)?.toList().orEmpty()
        val snapshot = settings.hydratedOrNull()
        if (snapshot != null && snapshot.mode == DeviceMode.HUB) {
            val subId = snapshot.sending.defaultSubId
            addresses.forEach { address ->
                runCatching {
                    if (!blockedRepo.isBlocked(address)) {
                        mirror.ensureGroupConversation(
                            listOf(PhoneAddress.of(address)),
                        )
                        probeManager.probeForEvidence(address, subId)
                    }
                }.onFailure {
                    Timber.w(it, "Imported-evidence auto-connect failed")
                }
            }
        }
        Result.success()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Timber.w(t, "ImportedEvidenceWorker failed")
        Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "imported_relay_evidence"

        /** Minutes between the import batch and the auto-connect. */
        const val DELAY_MINUTES: Long = 3L

        private const val KEY_ADDRESSES = "addresses"

        /**
         * Queues one auto-connect link for [addresses].
         * APPEND_OR_REPLACE: batches queue behind each other
         * instead of replacing, so no page's evidence is lost.
         */
        fun enqueue(context: Context, addresses: List<String>) {
            val request = OneTimeWorkRequestBuilder<ImportedEvidenceWorker>()
                .setInitialDelay(DELAY_MINUTES, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build(),
                )
                .setInputData(
                    workDataOf(KEY_ADDRESSES to addresses.toTypedArray()),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
        }
    }
}
