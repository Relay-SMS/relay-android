/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.mmsdownload

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.PendingMmsDownloadDao
import com.relay.sms.data.local.db.entity.PendingMmsDownloadEntity
import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import com.relay.sms.data.mms.MmsDownloadRetryPolicy
import com.relay.sms.data.mms.MmsDownloader
import com.relay.sms.system.notifications.MmsFailureNotifier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Schema v61 — the persisted-download life cycle: register before the
 * first attempt, dedupe a repeat push, mark failures, the bounded
 * automatic schedule, manual retry until expiry, expiry cleanup, and
 * success cleanup. The DAO is an in-memory fake; WorkManager scheduling
 * is recorded through the manager's test seams.
 */
class MmsDownloadRetryManagerTest {

    private class FakeDao : PendingMmsDownloadDao {
        val rows = linkedMapOf<Long, PendingMmsDownloadEntity>()
        private var nextId = 1L
        private val flow = MutableStateFlow<List<PendingMmsDownloadEntity>>(emptyList())

        private fun publish() {
            flow.value = rows.values.sortedBy { it.createdAt }
        }

        override suspend fun insert(row: PendingMmsDownloadEntity): Long {
            if (rows.values.any { it.dedupeKey == row.dedupeKey }) return -1L
            val id = nextId++
            rows[id] = row.copy(id = id)
            publish()
            return id
        }

        override suspend fun byId(id: Long): PendingMmsDownloadEntity? = rows[id]

        override suspend fun byDedupeKey(dedupeKey: String): PendingMmsDownloadEntity? =
            rows.values.firstOrNull { it.dedupeKey == dedupeKey }

        override fun observeAll(): Flow<List<PendingMmsDownloadEntity>> = flow

        override suspend fun updateState(
            id: Long,
            state: PendingMmsDownloadState,
            attempts: Int,
            updatedAt: Long,
        ) {
            rows[id]?.let {
                rows[id] = it.copy(state = state, attempts = attempts, updatedAt = updatedAt)
            }
            publish()
        }

        override suspend fun updateTarget(
            id: Long,
            contentLocation: String,
            expiryAt: Long,
            updatedAt: Long,
        ) {
            rows[id]?.let {
                rows[id] = it.copy(
                    contentLocation = contentLocation,
                    expiryAt = expiryAt,
                    updatedAt = updatedAt,
                )
            }
            publish()
        }

        override suspend fun deleteById(id: Long) {
            rows.remove(id)
            publish()
        }

        override suspend fun expired(now: Long): List<PendingMmsDownloadEntity> =
            rows.values.filter { it.expiryAt <= now }
    }

    private val dao = FakeDao()
    private val downloader = mockk<MmsDownloader>()
    private val notifier = mockk<MmsFailureNotifier>(relaxed = true)
    private val scheduled = mutableListOf<Pair<Long, Long>>()
    private val cancelled = mutableListOf<Long>()
    private var now = 1_800_000_000_000L
    private var downloadOutcome: Outcome<Unit> = Outcome.Success(Unit)
    private var downloadCalls = 0

    private fun manager(): MmsDownloadRetryManager {
        every {
            downloader.download(any(), any(), any(), any(), any())
        } answers {
            downloadCalls++
            downloadOutcome
        }
        coEvery { notifier.notifyFailure(any(), any(), any(), any()) } returns Unit
        return MmsDownloadRetryManager(
            dao = dao,
            downloader = downloader,
            failureNotifier = notifier,
            recorder = mockk(relaxed = true),
            context = mockk<Context>(relaxed = true),
        ).apply {
            scheduleAutoRetry = { id, delay -> scheduled += id to delay }
            cancelAutoRetry = { id -> cancelled += id }
            nowMs = { now }
        }
    }

    private suspend fun push(manager: MmsDownloadRetryManager, expirySec: Long = -1L) {
        manager.onWapPush(
            contentLocation = "http://mmsc.example/msg?token=secret",
            transactionId = "TX-1",
            sender = "+15550102030",
            subId = 1,
            expiryEpochSeconds = expirySec,
        )
    }

    @Test
    fun `the download is persisted before the first attempt`() = runTest {
        val manager = manager()
        push(manager)

        assertThat(downloadCalls).isEqualTo(1)
        val row = dao.rows.values.single()
        assertThat(row.state).isEqualTo(PendingMmsDownloadState.DOWNLOADING)
        assertThat(row.attempts).isEqualTo(1)
        assertThat(row.expiryAt)
            .isEqualTo(now + MmsDownloadRetryPolicy.DEFAULT_EXPIRY_MS)
        verify {
            downloader.download(
                "http://mmsc.example/msg?token=secret",
                "TX-1",
                "+15550102030",
                1,
                row.id,
            )
        }
    }

    @Test
    fun `a repeat push while downloading starts no second attempt`() = runTest {
        val manager = manager()
        push(manager)
        push(manager)

        assertThat(downloadCalls).isEqualTo(1)
        assertThat(dao.rows).hasSize(1)
    }

    @Test
    fun `failure marks the row, schedules the first retry, and notifies with retry`() =
        runTest {
            val manager = manager()
            push(manager)
            val id = dao.rows.keys.single()

            manager.onDownloadFailed(id, "+15550102030")

            val row = dao.rows.getValue(id)
            assertThat(row.state).isEqualTo(PendingMmsDownloadState.PENDING)
            assertThat(scheduled)
                .containsExactly(id to MmsDownloadRetryPolicy.FIRST_AUTO_RETRY_DELAY_MS)
            coVerify {
                notifier.notifyFailure(
                    MmsFailureNotifier.Reason.DOWNLOAD_FAILED,
                    "+15550102030",
                    null,
                    id,
                )
            }
        }

    @Test
    fun `automatic retries stop after two and the row rests failed`() = runTest {
        val manager = manager()
        push(manager)
        val id = dao.rows.keys.single()

        manager.onDownloadFailed(id, null)
        assertThat(manager.retryAutomatically(id)).isTrue()
        manager.onDownloadFailed(id, null)
        assertThat(manager.retryAutomatically(id)).isTrue()
        manager.onDownloadFailed(id, null)

        assertThat(downloadCalls).isEqualTo(3)
        // Two retry backoffs, then one wake at the carrier expiry so
        // the expired notification is timely with no manual tap.
        assertThat(scheduled.map { it.second }).containsExactly(
            MmsDownloadRetryPolicy.FIRST_AUTO_RETRY_DELAY_MS,
            MmsDownloadRetryPolicy.SECOND_AUTO_RETRY_DELAY_MS,
            MmsDownloadRetryPolicy.DEFAULT_EXPIRY_MS,
        ).inOrder()
        assertThat(dao.rows.getValue(id).state)
            .isEqualTo(PendingMmsDownloadState.FAILED)
        assertThat(manager.retryAutomatically(id)).isFalse()
        assertThat(downloadCalls).isEqualTo(3)
    }

    @Test
    fun `manual retry is allowed after the automatic schedule is spent`() = runTest {
        val manager = manager()
        push(manager)
        val id = dao.rows.keys.single()
        repeat(3) {
            manager.onDownloadFailed(id, null)
            if (it < 2) manager.retryAutomatically(id)
        }
        assertThat(dao.rows.getValue(id).state)
            .isEqualTo(PendingMmsDownloadState.FAILED)

        assertThat(manager.retryManually(id)).isTrue()

        assertThat(downloadCalls).isEqualTo(4)
        assertThat(dao.rows.getValue(id).attempts).isEqualTo(4)
        assertThat(cancelled).contains(id)
    }

    @Test
    fun `manual retry while downloading does nothing`() = runTest {
        val manager = manager()
        push(manager)
        val id = dao.rows.keys.single()

        assertThat(manager.retryManually(id)).isFalse()
        assertThat(downloadCalls).isEqualTo(1)
    }

    @Test
    fun `a stale downloading row retries by hand after process death`() = runTest {
        val manager = manager()
        push(manager)
        val id = dao.rows.keys.single()
        // No result ever arrives; 31 minutes later the row is stale,
        // not an attempt in flight.
        now += MmsDownloadRetryPolicy.STALE_DOWNLOADING_MS + 60_000L

        assertThat(manager.retryManually(id)).isTrue()
        assertThat(downloadCalls).isEqualTo(2)
    }

    @Test
    fun `past expiry a manual retry deletes the row and notifies expired`() = runTest {
        val manager = manager()
        push(manager, expirySec = (now + 60_000L) / 1_000L)
        val id = dao.rows.keys.single()
        manager.onDownloadFailed(id, null)
        now += 120_000L

        assertThat(manager.retryManually(id)).isFalse()

        assertThat(dao.rows).isEmpty()
        assertThat(downloadCalls).isEqualTo(1)
        coVerify {
            notifier.notifyFailure(
                MmsFailureNotifier.Reason.EXPIRED,
                "+15550102030",
                null,
                null,
            )
        }
    }

    @Test
    fun `a failure arriving past expiry expires instead of scheduling`() = runTest {
        val manager = manager()
        push(manager, expirySec = (now + 60_000L) / 1_000L)
        val id = dao.rows.keys.single()
        now += 120_000L

        manager.onDownloadFailed(id, null)

        assertThat(dao.rows).isEmpty()
        assertThat(scheduled).isEmpty()
        coVerify {
            notifier.notifyFailure(
                MmsFailureNotifier.Reason.EXPIRED,
                "+15550102030",
                null,
                null,
            )
        }
    }

    @Test
    fun `success deletes the row, cancels work, and dismisses the notification`() =
        runTest {
            val manager = manager()
            push(manager)
            val id = dao.rows.keys.single()
            manager.onDownloadFailed(id, null)

            manager.onDownloadSucceeded(id, "+15550102030")

            assertThat(dao.rows).isEmpty()
            assertThat(cancelled).contains(id)
            verify { notifier.dismissFailure("+15550102030") }
        }

    @Test
    fun `a synchronous downloader refusal is a failed attempt`() = runTest {
        downloadOutcome = Outcome.Failure(AppError.Telephony("refused"))
        val manager = manager()
        push(manager)

        val row = dao.rows.values.single()
        assertThat(row.attempts).isEqualTo(1)
        assertThat(row.state).isEqualTo(PendingMmsDownloadState.PENDING)
        assertThat(scheduled.map { it.second })
            .containsExactly(MmsDownloadRetryPolicy.FIRST_AUTO_RETRY_DELAY_MS)
    }

    @Test
    fun `failure with no persisted row still notifies, without a retry`() = runTest {
        val manager = manager()
        manager.onDownloadFailed(null, "+15550102030")
        coVerify {
            notifier.notifyFailure(
                MmsFailureNotifier.Reason.DOWNLOAD_FAILED,
                "+15550102030",
                null,
                null,
            )
        }
    }
}
