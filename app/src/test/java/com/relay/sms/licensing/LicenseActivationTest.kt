/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Server activation — the wire shape, the verdict reading,
 * and the contact throttle. The endpoint answers 200 for
 * accepts and refusals alike; only transport failure, 429
 * and 5xx mean "no answer", and only the named blocked
 * reasons may persistently block a key.
 */
class LicenseActivationTest {

    @Test
    fun `request carries key id version platform count and intent`() {
        val json = activationRequestJson(
            ActivationRequest(
                licenseKey = "RELAY1.abc.def",
                activationId = "install-1",
                appVersion = "1.0.0",
                deviceCount = 3,
                intent = ActivationIntent.ACTIVATE,
            ),
        )
        assertThat(json).contains("\"license_key\":\"RELAY1.abc.def\"")
        assertThat(json).contains("\"activation_id\":\"install-1\"")
        assertThat(json).contains("\"app_version\":\"1.0.0\"")
        assertThat(json).contains("\"platform\":\"android\"")
        assertThat(json).contains("\"device_count\":3")
        assertThat(json).contains("\"intent\":\"activate\"")
    }

    @Test
    fun `unknown device count is omitted not guessed`() {
        val json = activationRequestJson(
            ActivationRequest("RLY-AAAA-BBBB-CCCC-DDDD", "id", "1.0.0", null, ActivationIntent.CHECK),
        )
        assertThat(json).doesNotContain("device_count")
        assertThat(json).contains("\"intent\":\"check\"")
    }

    @Test
    fun `valid answer claims and carries the refreshed key`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":true,"plan":"monthly","status":"active",""" +
                """"expires_at":"2027-01-01T00:00:00.000Z","tier":"pro",""" +
                """"refreshed_key":"RELAY1.new.sig"}""",
        )
        val claimed = outcome as ActivationOutcome.Claimed
        assertThat(claimed.refreshedKey).isEqualTo("RELAY1.new.sig")
        assertThat(claimed.serverExpiresAtMs).isEqualTo(1798761600000L)
        assertThat(claimed.grace).isFalse()
        assertThat(claimed.plan).isEqualTo("monthly")
    }

    @Test
    fun `grace is a claim not a block`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":true,"status":"grace","expires_at":"2026-12-10T00:00:00.000Z"}""",
        )
        assertThat((outcome as ActivationOutcome.Claimed).grace).isTrue()
    }

    @Test
    fun `every blocked reason blocks`() {
        for (reason in BLOCKED_REASONS) {
            val outcome = parseActivationResponse(
                200,
                """{"valid":false,"reason":"$reason","status":"active"}""",
            )
            assertThat(outcome).isEqualTo(ActivationOutcome.Blocked(reason))
        }
    }

    @Test
    fun `expired status blocks even without a reason field`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":false,"status":"expired","expires_at":"2026-01-01T00:00:00.000Z"}""",
        )
        assertThat(outcome).isEqualTo(ActivationOutcome.Blocked("expired"))
    }

    @Test
    fun `unknown key is rejected not blocked`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":false,"reason":"unknown_key"}""",
        )
        assertThat(outcome).isEqualTo(ActivationOutcome.Rejected("unknown_key"))
    }

    @Test
    fun `offline rate limited and server errors change nothing`() {
        assertThat(parseActivationResponse(null, null))
            .isEqualTo(ActivationOutcome.Unavailable)
        assertThat(parseActivationResponse(429, """{"error":"Slow down."}"""))
            .isEqualTo(ActivationOutcome.Unavailable)
        assertThat(parseActivationResponse(503, "oops"))
            .isEqualTo(ActivationOutcome.Unavailable)
        assertThat(parseActivationResponse(200, null))
            .isEqualTo(ActivationOutcome.Unavailable)
    }

    @Test
    fun `legacy key shape needs the server`() {
        assertThat(LicenseKey.isServerKey("RLY-AB12-CD34-EF56-GH78")).isTrue()
        assertThat(LicenseKey.isServerKey("RELAY1.abc.def")).isFalse()
        assertThat(LicenseKey.isServerKey("RLY-short")).isFalse()
    }

    private fun due(
        hasKey: Boolean = true,
        blocked: String? = null,
        pending: Boolean = false,
        lastAttempt: Long = 0L,
        lastCheck: Long = 0L,
        now: Long,
        force: Boolean = false,
    ) = activationDue(hasKey, blocked, pending, lastAttempt, lastCheck, now, force)

    @Test
    fun `no key or a blocked key never contacts the server`() {
        val day = ACTIVATION_CHECK_INTERVAL_MS * 2
        assertThat(due(hasKey = false, now = day)).isNull()
        assertThat(due(blocked = "superseded", now = day, force = true)).isNull()
    }

    @Test
    fun `pending claim retries on the short interval as activate`() {
        val start = 1_000_000L
        assertThat(
            due(pending = true, lastAttempt = start, now = start + ACTIVATION_RETRY_INTERVAL_MS - 1),
        ).isNull()
        assertThat(
            due(pending = true, lastAttempt = start, now = start + ACTIVATION_RETRY_INTERVAL_MS),
        ).isEqualTo(ActivationIntent.ACTIVATE)
    }

    @Test
    fun `settled claim rechecks daily and on the pro screen`() {
        val start = 1_000_000L
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + ACTIVATION_CHECK_INTERVAL_MS - 1),
        ).isNull()
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + ACTIVATION_CHECK_INTERVAL_MS),
        ).isEqualTo(ActivationIntent.CHECK)
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + ACTIVATION_MIN_INTERVAL_MS, force = true),
        ).isEqualTo(ActivationIntent.CHECK)
    }

    @Test
    fun `forced checks are still floored`() {
        val start = 1_000_000L
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + 1_000L, force = true),
        ).isNull()
    }
}
