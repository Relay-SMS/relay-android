/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import org.junit.jupiter.api.Test

/**
 * Schema v61 — the pure retry decisions: dedupe, expiry, the bounded
 * automatic schedule, manual-retry permission, repeat-push handling,
 * and the bubble match.
 */
class MmsDownloadRetryPolicyTest {

    private val now = 1_800_000_000_000L

    @Test
    fun `dedupe key is stable per transaction and SIM, and hashed`() {
        val key = MmsDownloadRetryPolicy.dedupeKey("TX-42", "http://mmsc.example/a?token=x", 1)
        assertThat(key).matches("[0-9a-f]{64}")
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey("TX-42", "http://mmsc.example/other", 1),
        ).isEqualTo(key)
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey("TX-42", "http://mmsc.example/a?token=x", 2),
        ).isNotEqualTo(key)
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey("TX-43", "http://mmsc.example/a?token=x", 1),
        ).isNotEqualTo(key)
    }

    @Test
    fun `dedupe falls back to the content location without a transaction id`() {
        val key = MmsDownloadRetryPolicy.dedupeKey(null, "http://mmsc.example/a", 1)
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey("  ", "http://mmsc.example/a", 1),
        ).isEqualTo(key)
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey(null, "http://mmsc.example/b", 1),
        ).isNotEqualTo(key)
        assertThat(
            MmsDownloadRetryPolicy.dedupeKey(null, "http://mmsc.example/a", 2),
        ).isNotEqualTo(key)
    }

    @Test
    fun `absent expiry defaults to 72 hours from receipt`() {
        assertThat(MmsDownloadRetryPolicy.resolveExpiryMs(-1L, now))
            .isEqualTo(now + MmsDownloadRetryPolicy.DEFAULT_EXPIRY_MS)
        assertThat(MmsDownloadRetryPolicy.DEFAULT_EXPIRY_MS)
            .isEqualTo(72L * 60L * 60L * 1_000L)
    }

    @Test
    fun `declared expiry is honoured, capped, and past stays past`() {
        val declaredSec = (now + 3_600_000L) / 1_000L
        assertThat(MmsDownloadRetryPolicy.resolveExpiryMs(declaredSec, now))
            .isEqualTo(declaredSec * 1_000L)
        val absurdSec = (now + 365L * 24L * 3_600_000L) / 1_000L
        assertThat(MmsDownloadRetryPolicy.resolveExpiryMs(absurdSec, now))
            .isEqualTo(now + MmsDownloadRetryPolicy.MAX_EXPIRY_MS)
        val pastSec = (now - 3_600_000L) / 1_000L
        assertThat(MmsDownloadRetryPolicy.resolveExpiryMs(pastSec, now))
            .isLessThan(now)
    }

    @Test
    fun `automatic retries are bounded at two with backoff`() {
        assertThat(MmsDownloadRetryPolicy.autoRetryDelayMs(1))
            .isEqualTo(MmsDownloadRetryPolicy.FIRST_AUTO_RETRY_DELAY_MS)
        assertThat(MmsDownloadRetryPolicy.autoRetryDelayMs(2))
            .isEqualTo(MmsDownloadRetryPolicy.SECOND_AUTO_RETRY_DELAY_MS)
        assertThat(MmsDownloadRetryPolicy.autoRetryDelayMs(3)).isNull()
        assertThat(MmsDownloadRetryPolicy.autoRetryDelayMs(10)).isNull()
        assertThat(MmsDownloadRetryPolicy.MAX_AUTO_ATTEMPTS).isEqualTo(3)
    }

    @Test
    fun `automatic retry stops at expiry`() {
        assertThat(
            MmsDownloadRetryPolicy.canAutoRetry(1, now + 60_000L, now),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.canAutoRetry(1, now, now),
        ).isFalse()
        assertThat(
            MmsDownloadRetryPolicy.canAutoRetry(3, now + 60_000L, now),
        ).isFalse()
    }

    @Test
    fun `manual retry is allowed until expiry however many attempts ran`() {
        val future = now + 60_000L
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.FAILED,
                future,
                now,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.PENDING,
                future,
                now,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.DOWNLOADING,
                future,
                now,
            ),
        ).isFalse()
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.FAILED,
                now,
                now,
            ),
        ).isFalse()
    }

    @Test
    fun `a repeat push in flight is ignored, after failure retries, expired replaces`() {
        val future = now + 60_000L
        assertThat(
            MmsDownloadRetryPolicy.registration(
                PendingMmsDownloadState.DOWNLOADING,
                future,
                now,
            ),
        ).isEqualTo(MmsDownloadRetryPolicy.Registration.ALREADY_IN_FLIGHT)
        assertThat(
            MmsDownloadRetryPolicy.registration(
                PendingMmsDownloadState.FAILED,
                future,
                now,
            ),
        ).isEqualTo(MmsDownloadRetryPolicy.Registration.START)
        assertThat(
            MmsDownloadRetryPolicy.registration(
                PendingMmsDownloadState.PENDING,
                future,
                now,
            ),
        ).isEqualTo(MmsDownloadRetryPolicy.Registration.START)
        assertThat(
            MmsDownloadRetryPolicy.registration(
                PendingMmsDownloadState.FAILED,
                now,
                now,
            ),
        ).isEqualTo(MmsDownloadRetryPolicy.Registration.REPLACE_EXPIRED)
    }

    @Test
    fun `bubble match needs the sender inside the time window`() {
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "+1 555 010 2030",
                "5550102030",
                now,
                now,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "+15550102030",
                "+15559998888",
                now,
                now,
            ),
        ).isFalse()
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "+15550102030",
                "+15550102030",
                now,
                now + MmsDownloadRetryPolicy.BUBBLE_MATCH_WINDOW_MS + 1,
            ),
        ).isFalse()
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                null,
                "+15550102030",
                now,
                now,
            ),
        ).isFalse()
    }

    @Test
    fun `bubble match finds the sender in a group member list`() {
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "+15550102030",
                "+15551112222;+15550102030;+15553334444",
                now,
                now,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "BANK-ALERT",
                "bank-alert",
                now,
                now,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.matchesBubble(
                "BANK-ALERT",
                "OTHER-ALERT",
                now,
                now,
            ),
        ).isFalse()
    }

    @Test
    fun `a stale downloading row is retryable, a fresh one is not`() {
        val future = now + MmsDownloadRetryPolicy.DEFAULT_EXPIRY_MS
        val staleAt = now - MmsDownloadRetryPolicy.STALE_DOWNLOADING_MS
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.DOWNLOADING,
                future,
                now,
                staleAt,
            ),
        ).isTrue()
        assertThat(
            MmsDownloadRetryPolicy.canManualRetry(
                PendingMmsDownloadState.DOWNLOADING,
                future,
                now,
                now,
            ),
        ).isFalse()
        assertThat(
            MmsDownloadRetryPolicy.registration(
                PendingMmsDownloadState.DOWNLOADING,
                future,
                now,
                staleAt,
            ),
        ).isEqualTo(MmsDownloadRetryPolicy.Registration.START)
    }
}
