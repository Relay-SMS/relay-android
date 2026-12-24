/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import android.content.Context
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.mms.MmsSystemWriteback
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.domain.model.MessageStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
/**
 * Round 36 — the stale-PENDING watchdog, foreground trigger.
 *
 * A lost send acknowledgement leaves a message showing
 * "Sending…" — the ack never arrives, so nothing flips the row
 * out of PENDING. The 12-hour [TelephonySyncWorker] is the
 * backstop for that (it runs the same timeout), but 12 hours is
 * a long time to stare at a spinner: this watchdog runs the
 * timeout when the app comes to the foreground, so a lost ack
 * flips the message to failed promptly instead.
 *
 * The rule is the worker's rule, unchanged: only OUTGOING rows
 * in PENDING older than 15 minutes flip (see
 * [MessageDao.timeoutStalePending] — a real carrier roundtrip is
 * usually under 30 s, so anything past 15 minutes is almost
 * certainly a missed sent-broadcast, and a genuinely in-flight
 * send is never touched). The query is idempotent (already
 * failed rows no longer match), so a rapid foreground/background
 * oscillation costs one cheap UPDATE per resume — no throttle,
 * no single-flight.
 *
 * No client-mode gate: a linked device has optimistic PENDING
 * rows of its own (its sends await the hub's ack), and the
 * worker backstop does not run there — the foreground trigger is
 * the only watchdog those rows get. A retry reuses the same
 * client key, so the hub dedups it; flipping a lost-ack row to
 * FAILED is safe on both modes.
 *
 * Round 38 — the foreground tick ([tickForever]): a message can
 * go stale while the app is already open (a send made minutes
 * ago whose ack never came), and without a tick it would sit on
 * "Sending…" until the next resume or the 12-hour worker. The
 * tick runs the same timeout every 5 minutes while the app is
 * in the foreground ([MainActivity] binds it to RESUMED), so a
 * stale row flips within ~5 minutes of going stale. The first
 * tick lands one interval after the loop starts — the resume
 * trigger already ran the check at foreground time, so there is
 * no double run.
 */
@Singleton
class StalePendingWatchdog @Inject constructor(
    private val messageDao: MessageDao,
    /**
     * System-store reconciliation before the timeout (see
     * [reconcileSystemSent]). Default `null` keeps tests compiling; Hilt
     * provides the real writeback.
     */
    private val systemWriteback: MmsSystemWriteback? = null,
    @ApplicationContext private val context: Context? = null,
) {

    /**
     * Flips every stale PENDING row to FAILED. Returns how many
     * flipped (0 when nothing was stale).
     */
    suspend fun runOnce(): Int {
        // Read proof wins over any earlier watchdog flip: heal
        // FAILED/PENDING rows carrying read_at before timing out
        // anything else, so terminal status syncs to linked devices.
        runCatching { messageDao.promoteReadOutgoingToDelivered() }
        val now = System.currentTimeMillis()
        // MMS first, reconciled against the system store,
        // on the same 15-minute clock as SMS. A shorter
        // 3-minute MMS clock shipped 2026-12-23 and was
        // reverted the same day: Android's MMS service
        // retries a dispatch internally for minutes on a
        // slow carrier route, so 3 minutes flipped
        // still-in-flight sends to May-have-sent, and
        // deleting the system outbox row never cleared
        // Android's internal queue (that queue is not the
        // provider row) — it only destroyed the SENT-box
        // reconciliation and the other-apps copy.
        val mmsFlipped = failStalePendingMms(
            messageDao,
            systemWriteback,
            now - MMS_PENDING_TIMEOUT_MS,
            context,
        )
        val flipped = messageDao.timeoutStalePending(
            now - PENDING_TIMEOUT_MS,
        )
        return mmsFlipped + flipped
    }

    /**
     * Runs [runOnce] every [TICK_INTERVAL_MS] until cancelled.
     * The first tick lands one interval after the loop starts
     * (the resume trigger covers the foreground moment itself).
     * A failed tick is logged and the loop carries on — a
     * transient database error must not silence the watchdog
     * for the rest of the session. Cancellation is honoured
     * (the [delay] throws; a cancellation landing inside
     * [runOnce] is rethrown, never logged as a failure).
     */
    suspend fun tickForever() {
        while (true) {
            delay(TICK_INTERVAL_MS)
            try {
                val flipped = runOnce()
                if (flipped > 0) {
                    Timber.i("Watchdog: %d stale PENDING -> FAILED (foreground tick)", flipped)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Foreground stale-PENDING tick failed")
            }
        }
    }

    companion object {

        /**
         * Reconciles stale PENDING MMS rows against the system store before
         * the timeout flips them: a row whose system copy already sits in
         * the SENT box was accepted by the carrier — only our result
         * broadcast was lost — so it promotes to SENT instead of showing
         * "Not sent" for a delivered message. Shared with the
         * [TelephonySyncWorker] backstop, which runs the same timeout.
         * Returns how many rows reconciled.
         */
        suspend fun reconcileSystemSent(
            messageDao: MessageDao,
            systemWriteback: MmsSystemWriteback,
            cutoffMs: Long,
        ): Int {
            var reconciled = 0
            for (row in messageDao.stalePendingMmsSystemRows(cutoffMs)) {
                if (systemWriteback.isInSentBox(row.mmsSystemId)) {
                    val written = messageDao.promoteStatusMonotonic(
                        row.id,
                        MessageStatus.SENT,
                        MessageStatus.SENT.rawValue,
                    )
                    if (written > 0) reconciled++
                }
            }
            if (reconciled > 0) {
                Timber.i("Watchdog: %d stale PENDING reconciled to SENT from system store", reconciled)
            }
            return reconciled
        }

        /**
         * A PENDING row older than this is stale — the same 15
         * minutes as the [TelephonySyncWorker] backstop. Keep the
         * two in sync: the foreground trigger and the worker are
         * the same watchdog on two cadences.
         */
        /**
         * Reconciles, then fails, outgoing MMS rows PENDING
         * past [cutoffMs]: a row already in the system SENT
         * box promotes to SENT (lost broadcast); any other
         * flips to FAILED with the watchdog error code
         * (May-have-sent wording, duplicate warning on
         * retry). The system outbox row is deliberately
         * KEPT: deleting it does not cancel or unblock
         * Android's internal MMS queue, and keeping it lets
         * a late completion still reconcile/mark SENT; the
         * 12-hour worker's outbox purge and the next retry
         * clean it up. Returns rows flipped to FAILED.
         * Shared with the [TelephonySyncWorker] backstop.
         */
        suspend fun failStalePendingMms(
            messageDao: MessageDao,
            systemWriteback: MmsSystemWriteback?,
            cutoffMs: Long,
            context: Context? = null,
        ): Int {
            var flipped = 0
            for (row in messageDao.stalePendingMmsSystemRows(cutoffMs)) {
                if (systemWriteback?.isInSentBox(row.mmsSystemId) == true) {
                    messageDao.promoteStatusMonotonic(
                        row.id,
                        MessageStatus.SENT,
                        MessageStatus.SENT.rawValue,
                    )
                } else {
                    // The DAO cutoff reads the Room row's date —
                    // message creation, which a retry never moves.
                    // The system row is re-inserted on every
                    // attempt, so its date is the attempt clock:
                    // a fresh one means this dispatch is still
                    // young, however old the message is.
                    val dispatchedAtMs =
                        systemWriteback?.systemRowDateMs(row.mmsSystemId)
                    val youngDispatch =
                        dispatchedAtMs != null && dispatchedAtMs >= cutoffMs
                    if (!youngDispatch) {
                        val written = messageDao.promoteStatusMonotonic(
                            row.id,
                            MessageStatus.FAILED,
                            MessageStatus.FAILED.rawValue,
                            errorCode = WATCHDOG_ERROR_CODE,
                        )
                        if (written > 0) {
                            flipped++
                            context?.let {
                                ThreadOpenDiagnostics(it).append(
                                    "media-send watchdog mms local=${row.id} " +
                                        "stuck-pending -> failed (may have sent)",
                                )
                            }
                        }
                    }
                }
            }
            return flipped
        }

        /** Watchdog timeout error code (see MessageDao). */
        const val WATCHDOG_ERROR_CODE = -2

        /**
         * Same 15 minutes as SMS. A 3-minute MMS clock
         * (2026-12-23) flipped dispatches Android was still
         * retrying internally to May-have-sent; reverted.
         */
        const val MMS_PENDING_TIMEOUT_MS = 15L * 60L * 1_000L

        const val PENDING_TIMEOUT_MS = 15L * 60L * 1_000L

        /**
         * How often the foreground tick re-runs the timeout
         * while the app is open. A row goes stale at most one
         * interval late, and the query is a cheap indexed
         * UPDATE, so 5 minutes costs nothing measurable.
         */
        const val TICK_INTERVAL_MS = 60L * 1_000L
    }
}
