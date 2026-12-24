/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.StalePendingMmsRow
import com.relay.sms.data.mms.MmsSystemWriteback
import com.relay.sms.domain.model.MessageStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 36 — the stale-PENDING watchdog's delegation: the
 * foreground trigger calls [MessageDao.timeoutStalePending] with
 * a cutoff 15 minutes in the past and returns how many rows
 * flipped. The SQL behavior itself (a stale PENDING flips, a
 * fresh one does not) is proven against a real database by
 * [StalePendingWatchdogDbTest] — a fake DAO here would only test
 * the fake.
 */
class StalePendingWatchdogTest {

    @Test fun `runOnce passes a 15-minute cutoff to the DAO and returns its count`() = runTest {
        val dao = mockk<MessageDao>()
        coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
        coEvery { dao.stalePendingMmsSystemRows(any()) } returns emptyList()
        coEvery { dao.timeoutStalePending(any()) } returns 2
        val watchdog = StalePendingWatchdog(dao)

        val before = System.currentTimeMillis()
        val flipped = watchdog.runOnce()
        val after = System.currentTimeMillis()

        assertThat(flipped).isEqualTo(2)
        coVerify(exactly = 1) { dao.timeoutStalePending(any()) }
        // The cutoff is "now minus 15 minutes", measured within
        // the call's own window (the two clocks bracket it: the
        // call ran after `before` and before `after`).
        coVerify {
            dao.timeoutStalePending(
                withArg { cutoff ->
                    assertThat(cutoff).isAtLeast(before - StalePendingWatchdog.PENDING_TIMEOUT_MS)
                    assertThat(cutoff).isAtMost(after - StalePendingWatchdog.PENDING_TIMEOUT_MS)
                },
            )
        }
    }

    @Test fun `runOnce returns zero when nothing was stale`() = runTest {
        val dao = mockk<MessageDao>()
        coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
        coEvery { dao.stalePendingMmsSystemRows(any()) } returns emptyList()
        coEvery { dao.timeoutStalePending(any()) } returns 0
        val watchdog = StalePendingWatchdog(dao)

        assertThat(watchdog.runOnce()).isEqualTo(0)
        coVerify(exactly = 1) { dao.timeoutStalePending(any()) }
    }

    @Test fun `runOnce reconciles a stale MMS already SENT in the system store`() = runTest {
        val dao = mockk<MessageDao>()
        coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
        val writeback = mockk<MmsSystemWriteback>()
        coEvery { dao.stalePendingMmsSystemRows(any()) } returns
            listOf(StalePendingMmsRow(id = 5L, mmsSystemId = 50L), StalePendingMmsRow(id = 6L, mmsSystemId = 60L))
        coEvery { writeback.isInSentBox(50L) } returns true
        coEvery { writeback.isInSentBox(60L) } returns false
        coEvery {
            dao.promoteStatusMonotonic(5L, MessageStatus.SENT, MessageStatus.SENT.rawValue, null, null)
        } returns 1
        coEvery {
            dao.promoteStatusMonotonic(
                6L,
                MessageStatus.FAILED,
                MessageStatus.FAILED.rawValue,
                StalePendingWatchdog.WATCHDOG_ERROR_CODE,
                null,
            )
        } returns 1
        coEvery { writeback.systemRowDateMs(60L) } returns 0L
        coEvery { dao.timeoutStalePending(any()) } returns 1
        val watchdog = StalePendingWatchdog(dao, writeback)

        val flipped = watchdog.runOnce()

        // The unreconciled MMS flips to FAILED; its system
        // outbox row is KEPT (deleting it never cleared
        // Android's internal queue). Bulk timeout adds its row.
        assertThat(flipped).isEqualTo(2)
        coVerify(exactly = 0) { writeback.delete(any()) }
        coVerify(exactly = 1) {
            dao.promoteStatusMonotonic(5L, MessageStatus.SENT, MessageStatus.SENT.rawValue, null, null)
        }
        coVerify(exactly = 1) {
            dao.promoteStatusMonotonic(
                6L,
                MessageStatus.FAILED,
                MessageStatus.FAILED.rawValue,
                StalePendingWatchdog.WATCHDOG_ERROR_CODE,
                null,
            )
        }
    }

    @Test fun `tickForever runs the check every minute, starting after the first interval`() =
        runTest {
            val dao = mockk<MessageDao>()
            coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
            coEvery { dao.stalePendingMmsSystemRows(any()) } returns emptyList()
            coEvery { dao.timeoutStalePending(any()) } returns 0
            val watchdog = StalePendingWatchdog(dao)

            backgroundScope.launch { watchdog.tickForever() }
            runCurrent()
            // The resume trigger covers the foreground moment
            // itself, so the loop waits a full interval first.
            coVerify(exactly = 0) { dao.timeoutStalePending(any()) }

            advanceTimeBy(StalePendingWatchdog.TICK_INTERVAL_MS)
            runCurrent()
            coVerify(exactly = 1) { dao.timeoutStalePending(any()) }

            advanceTimeBy(StalePendingWatchdog.TICK_INTERVAL_MS)
            runCurrent()
            coVerify(exactly = 2) { dao.timeoutStalePending(any()) }
        }

    @Test fun `tickForever keeps ticking after a failed check`() = runTest {
        val dao = mockk<MessageDao>()
        coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
        coEvery { dao.stalePendingMmsSystemRows(any()) } returns emptyList()
        var calls = 0
        coEvery { dao.timeoutStalePending(any()) } coAnswers {
            calls++
            if (calls == 1) error("transient database error") else 0
        }
        val watchdog = StalePendingWatchdog(dao)

        backgroundScope.launch { watchdog.tickForever() }
        advanceTimeBy(StalePendingWatchdog.TICK_INTERVAL_MS)
        runCurrent()
        coVerify(exactly = 1) { dao.timeoutStalePending(any()) }

        advanceTimeBy(StalePendingWatchdog.TICK_INTERVAL_MS)
        runCurrent()
        coVerify(exactly = 2) { dao.timeoutStalePending(any()) }
    }

    @Test fun `a just-retried MMS is not flipped however old the message is`() = runTest {
        // The DAO cutoff reads message creation; a retry does
        // not move it. The system row is re-inserted per
        // attempt, so a fresh system-row date = young dispatch.
        val dao = mockk<MessageDao>()
        coEvery { dao.promoteReadOutgoingToDelivered() } returns 0
        val writeback = mockk<MmsSystemWriteback>()
        coEvery { dao.stalePendingMmsSystemRows(any()) } returns
            listOf(StalePendingMmsRow(id = 7L, mmsSystemId = 70L))
        coEvery { writeback.isInSentBox(70L) } returns false
        coEvery { writeback.systemRowDateMs(70L) } returns System.currentTimeMillis()
        coEvery { dao.timeoutStalePending(any()) } returns 0
        val watchdog = StalePendingWatchdog(dao, writeback)

        assertThat(watchdog.runOnce()).isEqualTo(0)
        coVerify(exactly = 0) {
            dao.promoteStatusMonotonic(any(), any(), any(), any(), any())
        }
    }
}
