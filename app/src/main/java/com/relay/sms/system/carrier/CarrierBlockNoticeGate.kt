/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.domain.carrier.CarrierBlockNotice
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.e2e.E2eNoticeStore
import timber.log.Timber

/**
 * The decision logic behind the carrier-blocking branch of
 * [com.relay.sms.system.receiver.SmsDeliverReceiver]
 * (2026-12-11), kept out of the receiver so it is testable on
 * plain JVM — the receiver is a Hilt entry point, and Hilt
 * weaves an `inject(context)` call into its real `onReceive`,
 * so calling it under MockK throws `MockKException` (see
 * [com.relay.sms.e2e.E2eHandshakeSmsGate], the same extraction
 * for the handshake-SMS branch). The receiver stays thin glue:
 * it hands the branch's inputs to [handle] and honors its
 * Boolean.
 *
 * One call handles one received SMS:
 * 1. A body that is not a carrier-blocking notice returns
 *    `false` before any write (the caller falls through to the
 *    fragment / handshake / reaction / plain-text paths).
 * 2. A notice is written to the system inbox first, like every
 *    SMS — the default-SMS-app duty, and the bulk import skips
 *    carrier notices, so it never re-surfaces as a bubble.
 * 3. The address's backoff is recorded ([CarrierBlockStore]):
 *    chunk dispatch, re-sends and automatic probes pause for
 *    it instead of deepening the carrier block.
 * 4. The 1:1 thread gets ONE deduped system pill
 *    ([E2eNoticeStore.recordCarrierBlocked]) — the honest,
 *    quiet trace of the episode. No conversation yet (the
 *    carrier noticed a number we have no thread with) means no
 *    pill; the backoff still applies.
 *
 * What a notice deliberately never does — the whole point of
 * the branch: no mirror bubble, no notification, no preview or
 * unread bump, no presence/last-seen stamp (the carrier is not
 * the peer being active), no plain-SMS streak toward ending
 * encryption, no evidence probe. Repeated notices after a
 * re-encryption therefore cannot re-trigger the
 * deactivation/re-probe cycle; they only refresh the backoff.
 *
 * A failure after the inbox write is logged, not rethrown
 * (except `CancellationException`): the notice is already
 * persisted where it belongs, and a backoff/pill failure must
 * not kill the receiver.
 */
class CarrierBlockNoticeGate(
    private val telephonyReader: TelephonyReader,
    private val conversationRepo: ConversationRepository,
    private val noticeStore: E2eNoticeStore,
    private val blockStore: CarrierBlockStore,
    private val recorder: E2eFailureRecorder,
    private val enableCarrierSafeMode: (suspend () -> Unit)? = null,
) {
    suspend fun handle(
        address: String,
        body: String,
        ts: Long,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!CarrierBlockNotice.isCarrierBlockNotice(body)) return false
        telephonyReader.insertInboxSms(address, body, ts, subId)
        // Freshness gate: only a notice received live (SMS
        // timestamp within FRESH_NOTICE_MS of arrival) starts a
        // cooldown. A delayed/old notice — and imported ones,
        // which the import path skips outright — must not pause
        // sending for a block that may already be over. It is
        // still suppressed as a bubble above.
        if (ts <= 0 || kotlin.math.abs(now - ts) > FRESH_NOTICE_MS) {
            recorder.recordEvent(
                "carrier-block-notice-stale",
                "Old carrier message-blocking notice suppressed; " +
                    "no cooldown started.",
            )
            return true
        }
        try {
            val blockedUntil = blockStore.recordNotice(address, now)
            enableCarrierSafeMode?.invoke()
            val automaticBlockedUntil = blockStore.automaticBlockedUntil(now)
            val conversationId = conversationRepo.findOneToOneConversationId(address)
            val pillRecorded = conversationId != null &&
                noticeStore.recordCarrierBlocked(
                    conversationId,
                    now,
                    blockedUntil,
                    automaticBlockedUntil,
                )
            // PII-free: the address never enters the log, only
            // the backoff shape does.
            recorder.recordEvent(
                "carrier-block-notice",
                "Carrier message-blocking notice received; " +
                    "HD sending paused for " +
                    "${(blockedUntil - now) / 60_000} min; " +
                    "automatic signals paused for " +
                    "${(automaticBlockedUntil - now) / 60_000} min; " +
                    "pill recorded=$pillRecorded; " +
                    "conversationId=$conversationId; " +
                    "noticeAgeMs=${now - ts}; " +
                    "global=${blockStore.isGloballyBlocked(now)}.",
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "Carrier-block notice handling failed")
        }
        return true
    }

    companion object {
        /**
         * A carrier notice counts as fresh — and starts the
         * cooldown — only when its SMS timestamp is within
         * this of arrival. Live notices arrive seconds after
         * the refused send; anything older is history.
         */
        const val FRESH_NOTICE_MS: Long = 15L * 60 * 1000
    }
}
