/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import java.security.MessageDigest

/**
 * The pure decisions behind retrying a failed MMS download: dedupe,
 * expiry, the bounded automatic-retry schedule, and matching a pending
 * download to an "Attachment not restored" bubble. No Android, no I/O —
 * every rule here is plain-JVM testable, and the manager that acts on
 * them stays thin glue.
 *
 * A retry is a download only: it spends no SMS, ever.
 */
object MmsDownloadRetryPolicy {

    /** Automatic retries after the first attempt; manual retry is uncapped. */
    const val MAX_AUTO_RETRIES: Int = 2

    /** Attempts the automatic schedule covers: the first try + its retries. */
    const val MAX_AUTO_ATTEMPTS: Int = 1 + MAX_AUTO_RETRIES

    /**
     * How long a download stays retryable when the carrier's
     * `m-notification.ind` carries no expiry: 72 hours, in line with the
     * retention window carriers commonly hold an MMS for.
     */
    const val DEFAULT_EXPIRY_MS: Long = 72L * 60L * 60L * 1_000L

    /**
     * Sanity ceiling on a carrier-declared expiry. The stored content
     * location can carry a token, so a row must not outlive a month
     * whatever the header claims.
     */
    const val MAX_EXPIRY_MS: Long = 30L * 24L * 60L * 60L * 1_000L

    /** Delay before the first automatic retry (after attempt 1 fails). */
    const val FIRST_AUTO_RETRY_DELAY_MS: Long = 5L * 60L * 1_000L

    /** Delay before the second automatic retry (after attempt 2 fails). */
    const val SECOND_AUTO_RETRY_DELAY_MS: Long = 30L * 60L * 1_000L

    /**
     * How far a content-less bubble's date may sit from the WAP push that
     * announced the download and still be offered as its retry target.
     * The members of a group MMS are unknown until the body downloads, so
     * sender + this window is the honest linkage available; 48 hours
     * covers a placeholder restored or imported well after the push.
     */
    const val BUBBLE_MATCH_WINDOW_MS: Long = 48L * 60L * 60L * 1_000L

    /**
     * The dedupe identity of one announced MMS: transaction id + SIM when
     * the carrier sent a transaction id (it is only unique per MMSC, hence
     * the SIM), otherwise a hash of the content location + SIM. Hashed
     * either way, so neither the transaction id nor a token-bearing URL
     * sits in the index in the clear.
     */
    fun dedupeKey(transactionId: String?, contentLocation: String, subId: Int?): String {
        val sim = subId?.toString().orEmpty()
        val raw = if (!transactionId.isNullOrBlank()) {
            "tx|${transactionId.length}:$transactionId|${sim.length}:$sim"
        } else {
            "loc|${contentLocation.length}:$contentLocation|${sim.length}:$sim"
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    /**
     * The expiry to store, epoch ms. [expiryEpochSeconds] is the
     * notification's `X-Mms-Expiry` as the PDU parser exposes it — already
     * absolute epoch seconds (a relative value is converted at parse
     * time), or -1 when the header is absent. Absent falls back to
     * [DEFAULT_EXPIRY_MS] from receipt; a declared value is honoured but
     * capped at [MAX_EXPIRY_MS] from receipt. A declared expiry already
     * in the past stays in the past: the MMS is gone, and saying so is
     * the truthful outcome.
     */
    fun resolveExpiryMs(expiryEpochSeconds: Long, nowMs: Long): Long {
        if (expiryEpochSeconds <= 0L) return nowMs + DEFAULT_EXPIRY_MS
        val declaredMs = expiryEpochSeconds * 1_000L
        return minOf(declaredMs, nowMs + MAX_EXPIRY_MS)
    }

    /** True once the carrier no longer holds the MMS. */
    fun isExpired(expiryAtMs: Long, nowMs: Long): Boolean = nowMs >= expiryAtMs

    /**
     * Delay before the next automatic retry given how many attempts have
     * started, or null when the automatic schedule is exhausted. Manual
     * retry is never bounded by this.
     */
    fun autoRetryDelayMs(attemptsStarted: Int): Long? = when (attemptsStarted) {
        1 -> FIRST_AUTO_RETRY_DELAY_MS
        2 -> SECOND_AUTO_RETRY_DELAY_MS
        else -> null
    }

    /** Whether an automatic retry may still start for this row. */
    fun canAutoRetry(attemptsStarted: Int, expiryAtMs: Long, nowMs: Long): Boolean =
        autoRetryDelayMs(attemptsStarted) != null && !isExpired(expiryAtMs, nowMs)

    /**
     * A DOWNLOADING row untouched this long is not an attempt in flight:
     * the process died (or the OS never reported a result) mid-download,
     * and without this the row would sit unretryable until expiry.
     */
    const val STALE_DOWNLOADING_MS: Long = 30L * 60L * 1_000L

    /** True when a DOWNLOADING row is stale enough to retry (see above). */
    fun isStaleDownloading(
        state: PendingMmsDownloadState,
        updatedAtMs: Long,
        nowMs: Long,
    ): Boolean =
        state == PendingMmsDownloadState.DOWNLOADING &&
            nowMs - updatedAtMs >= STALE_DOWNLOADING_MS

    /**
     * Whether the user may retry by hand: always, until expiry — except
     * while an attempt is genuinely in flight or the row is finished.
     * A stale DOWNLOADING row (process death, lost result) retries.
     */
    fun canManualRetry(
        state: PendingMmsDownloadState,
        expiryAtMs: Long,
        nowMs: Long,
        updatedAtMs: Long = nowMs,
    ): Boolean {
        val notDownloadingFresh = state != PendingMmsDownloadState.DOWNLOADING ||
            isStaleDownloading(state, updatedAtMs, nowMs)
        return !isExpired(expiryAtMs, nowMs) &&
            notDownloadingFresh &&
            state != PendingMmsDownloadState.DONE &&
            state != PendingMmsDownloadState.EXPIRED
    }

    /** What a repeated WAP push for an already-known MMS should do. */
    enum class Registration {
        /** Start a download attempt now. */
        START,

        /** An attempt is already in flight; a second one would duplicate it. */
        ALREADY_IN_FLIGHT,

        /** The known row is past expiry; replace it with the fresh push. */
        REPLACE_EXPIRED,
    }

    /**
     * Decides a repeated WAP push. A push arriving while a download runs
     * is the carrier repeating itself and must not start a second fetch;
     * a push arriving after a failure is a fresh announcement of the same
     * MMS and retries it; a push for an expired row replaces it, since
     * the carrier is announcing the MMS again with a live URL.
     */
    fun registration(
        existingState: PendingMmsDownloadState,
        existingExpiryAtMs: Long,
        nowMs: Long,
        existingUpdatedAtMs: Long = nowMs,
    ): Registration = when {
        isExpired(existingExpiryAtMs, nowMs) -> Registration.REPLACE_EXPIRED
        existingState == PendingMmsDownloadState.DOWNLOADING &&
            !isStaleDownloading(existingState, existingUpdatedAtMs, nowMs) ->
            Registration.ALREADY_IN_FLIGHT
        else -> Registration.START
    }

    /**
     * Whether [sender] (the announced MMS sender) plausibly sent the
     * content-less bubble at [messageDateMs] whose address is
     * [messageAddress]. The bubble address may be a group member list
     * (`a;b;c`); the sender matching any member counts. Numbers compare
     * on their last nine digits, so national and international forms of
     * the same number match; an alphanumeric sender must match exactly,
     * ignoring case. The dates must sit inside [BUBBLE_MATCH_WINDOW_MS].
     */
    fun matchesBubble(
        sender: String?,
        messageAddress: String,
        createdAtMs: Long,
        messageDateMs: Long,
    ): Boolean {
        if (sender.isNullOrBlank()) return false
        if (kotlin.math.abs(messageDateMs - createdAtMs) > BUBBLE_MATCH_WINDOW_MS) return false
        return messageAddress.split(';').any { member -> sameSender(sender, member.trim()) }
    }

    private fun sameSender(a: String, b: String): Boolean {
        val digitsA = a.filter { it.isDigit() }
        val digitsB = b.filter { it.isDigit() }
        val numericA = digitsA.length >= MIN_NUMBER_DIGITS && a.none { it.isLetter() }
        val numericB = digitsB.length >= MIN_NUMBER_DIGITS && b.none { it.isLetter() }
        return if (numericA && numericB) {
            digitsA.takeLast(SUFFIX_DIGITS) == digitsB.takeLast(SUFFIX_DIGITS)
        } else {
            a.equals(b, ignoreCase = true)
        }
    }

    private const val MIN_NUMBER_DIGITS: Int = 7
    private const val SUFFIX_DIGITS: Int = 9
}
