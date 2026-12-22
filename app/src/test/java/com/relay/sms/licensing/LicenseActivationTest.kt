/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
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
        // Older server silence is unknown, not "not cancelled".
        assertThat(claimed.cancelAtPeriodEnd).isNull()
    }

    @Test
    fun `cancelled renewal verdict is carried`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":true,"plan":"annual","status":"active",""" +
                """"cancel_at_period_end":true}""",
        )
        assertThat(
            (outcome as ActivationOutcome.Claimed).cancelAtPeriodEnd,
        ).isTrue()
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
        explicit: Boolean = false,
    ) = activationDue(
        hasKey,
        blocked,
        pending,
        lastAttempt,
        lastCheck,
        now,
        explicit,
    )

    @Test
    fun `no key or a blocked key never contacts the server`() {
        val later = ACTIVATION_MONTHLY_CHECK_INTERVAL_MS * 2
        assertThat(due(hasKey = false, now = later, explicit = true)).isNull()
        assertThat(due(hasKey = false, now = later)).isNull()
        assertThat(due(blocked = "superseded", now = later, explicit = true)).isNull()
        assertThat(due(blocked = "superseded", now = later)).isNull()
    }

    @Test
    fun `installed key checks once every 30 days and not before`() {
        // App open / resume / network regain stay silent
        // until the month is up; then one check (or the
        // claim owed from an offline install) is due.
        val start = 1_000_000L
        val month = ACTIVATION_MONTHLY_CHECK_INTERVAL_MS
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + month - 1),
        ).isNull()
        assertThat(
            due(lastAttempt = start, lastCheck = start, now = start + month),
        ).isEqualTo(ActivationIntent.CHECK)
        assertThat(
            due(
                pending = true,
                lastAttempt = start,
                lastCheck = start,
                now = start + month,
            ),
        ).isEqualTo(ActivationIntent.ACTIVATE)
        // A due check that just failed retries at most daily.
        assertThat(
            due(
                lastAttempt = start + month,
                lastCheck = start,
                now = start + month + ACTIVATION_MONTHLY_RETRY_INTERVAL_MS - 1,
            ),
        ).isNull()
        assertThat(
            due(
                lastAttempt = start + month,
                lastCheck = start,
                now = start + month + ACTIVATION_MONTHLY_RETRY_INTERVAL_MS,
            ),
        ).isEqualTo(ActivationIntent.CHECK)
    }

    @Test
    fun `pro screen checks a settled claim and claims a pending one`() {
        val start = 1_000_000L
        assertThat(
            due(
                lastAttempt = start,
                now = start + ACTIVATION_MIN_INTERVAL_MS,
                explicit = true,
            ),
        ).isEqualTo(ActivationIntent.CHECK)
        assertThat(
            due(
                pending = true,
                lastAttempt = start,
                now = start + ACTIVATION_MIN_INTERVAL_MS,
                explicit = true,
            ),
        ).isEqualTo(ActivationIntent.ACTIVATE)
        // Re-entering the screen inside the floor is silent.
        assertThat(
            due(
                lastAttempt = start,
                now = start + ACTIVATION_MIN_INTERVAL_MS - 1,
                explicit = true,
            ),
        ).isNull()
    }

    @Test
    fun `sync version tier and status are parsed and sent back`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":true,"plan":"annual","status":"active",""" +
                """"expires_at":"2027-01-01T00:00:00.000Z","tier":"cloud",""" +
                """"sync_version":42,"refreshed_key":"RELAY1.new.sig"}""",
        )
        val claimed = outcome as ActivationOutcome.Claimed
        assertThat(claimed.tier).isEqualTo("cloud")
        assertThat(claimed.status).isEqualTo("active")
        assertThat(claimed.syncVersion).isEqualTo(42L)
        val json = activationRequestJson(
            ActivationRequest(
                licenseKey = "RELAY1.abc.def",
                activationId = "install-1",
                appVersion = "1.0.0",
                deviceCount = null,
                intent = ActivationIntent.CHECK,
                syncVersion = 42L,
            ),
        )
        assertThat(json).contains("\"sync_version\":42")
        // An unnamed / unknown tier or version stays null,
        // never guessed.
        val bare = parseActivationResponse(
            200,
            """{"valid":true,"status":"active","tier":"gold"}""",
        ) as ActivationOutcome.Claimed
        assertThat(bare.tier).isNull()
        assertThat(bare.syncVersion).isNull()
    }

    @Test
    fun `pending refund change and ack request are parsed`() {
        val outcome = parseActivationResponse(
            200,
            """{"valid":true,"status":"active","sync_version":9,""" +
                """"pending_change":{"id":"chg_1","action":"refund",""" +
                """"expires_at":"2026-12-23T00:00:00.000Z",""" +
                """"requires_deactivation":true}}""",
        ) as ActivationOutcome.Claimed
        assertThat(outcome.pendingChange).isEqualTo(
            PendingLicenseChange(
                "chg_1",
                "refund",
                true,
                expiresAtMs = java.time.Instant.parse(
                    "2026-12-23T00:00:00.000Z",
                ).toEpochMilli(),
            ),
        )
        val json = activationRequestJson(
            ActivationRequest(
                licenseKey = "RELAY1.abc.def",
                activationId = "install-1",
                appVersion = "1.0.0",
                deviceCount = null,
                intent = ActivationIntent.ACK_CHANGE,
                changeId = "chg_1",
            ),
        )
        assertThat(json).contains("\"intent\":\"ack_change\"")
        assertThat(json).contains("\"change_id\":\"chg_1\"")
        // A deactivated-for-refund phone still retries its ack.
        assertThat(
            activationDue(
                hasKey = true,
                blockedReason = "refunded",
                claimPending = false,
                lastAttemptMs = 0L,
                lastCheckMs = 0L,
                nowMs = PENDING_CHANGE_ACK_RETRY_MS,
                explicit = false,
                pendingChangeAck = true,
            ),
        ).isEqualTo(ActivationIntent.ACK_CHANGE)
    }

    private fun claimed(
        plan: String? = "monthly",
        tier: String? = "pro",
        syncVersion: Long? = 1L,
    ) = ActivationOutcome.Claimed(
        refreshedKey = "RELAY1.new.sig",
        serverExpiresAtMs = 2_000L,
        grace = false,
        plan = plan,
        tier = tier,
        status = "active",
        syncVersion = syncVersion,
    )

    @Test
    fun `refreshed key is stored when the plan changed`() {
        // Monthly -> annual upgrade on the site: same tier,
        // later expiry, new plan — the refreshed key wins.
        assertThat(
            shouldStoreRefreshedKey(
                currentTier = "pro",
                currentExpiresAtMs = 1_000L,
                currentPlan = "monthly",
                storedSyncVersion = 1L,
                outcome = claimed(plan = "annual", syncVersion = 2L),
                refreshedTier = "pro",
                refreshedExpiresAtMs = 2_000L,
            ),
        ).isTrue()
        // Plan alone moving (same expiry) also stores it.
        assertThat(
            shouldStoreRefreshedKey(
                currentTier = "pro",
                currentExpiresAtMs = 2_000L,
                currentPlan = "monthly",
                storedSyncVersion = 1L,
                outcome = claimed(plan = "annual", syncVersion = 1L),
                refreshedTier = "pro",
                refreshedExpiresAtMs = 2_000L,
            ),
        ).isTrue()
    }

    @Test
    fun `refreshed key is stored on tier expiry and version changes`() {
        val base = { outcome: ActivationOutcome.Claimed, tier: String, exp: Long? ->
            shouldStoreRefreshedKey(
                currentTier = "pro",
                currentExpiresAtMs = 2_000L,
                currentPlan = "monthly",
                storedSyncVersion = 1L,
                outcome = outcome,
                refreshedTier = tier,
                refreshedExpiresAtMs = exp,
            )
        }
        assertThat(base(claimed(tier = "cloud"), "cloud", 2_000L)).isTrue()
        assertThat(base(claimed(), "pro", 3_000L)).isTrue()
        assertThat(base(claimed(syncVersion = 2L), "pro", 2_000L)).isTrue()
        // A legacy key with no signed claims always exchanges.
        assertThat(
            shouldStoreRefreshedKey(
                currentTier = null,
                currentExpiresAtMs = null,
                currentPlan = null,
                storedSyncVersion = null,
                outcome = claimed(),
                refreshedTier = "pro",
                refreshedExpiresAtMs = 2_000L,
            ),
        ).isTrue()
    }

    @Test
    fun `a refreshed key that changes nothing is not stored`() {
        assertThat(
            shouldStoreRefreshedKey(
                currentTier = "pro",
                currentExpiresAtMs = 2_000L,
                currentPlan = "monthly",
                storedSyncVersion = 1L,
                outcome = claimed(),
                refreshedTier = "pro",
                refreshedExpiresAtMs = 2_000L,
            ),
        ).isFalse()
    }

    @Test
    fun `remove response change result action and record are parsed`() {
        // Pending cancellation applied by the Remove round.
        val outcome = parseActivationResponse(
            200,
            """{"change_result":{"id":"chg_9","action":"cancel",""" +
                """"status":"applied"},"valid":true,"plan":"monthly",""" +
                """"status":"active","tier":"cloud",""" +
                """"expires_at":"2027-01-01T00:00:00.000Z",""" +
                """"cancel_at_period_end":true}""",
        ) as ActivationOutcome.Claimed
        assertThat(outcome.changeResult).isEqualTo(
            LicenseChangeResult("chg_9", "applied", "cancel"),
        )
        // The nested status never masquerades as the record's.
        assertThat(outcome.status).isEqualTo("active")
        assertThat(outcome.plan).isEqualTo("monthly")
        assertThat(outcome.tier).isEqualTo("cloud")
        assertThat(outcome.cancelAtPeriodEnd).isTrue()
        // A remove that confirms a cancellation may answer
        // valid:false (activation gone) with the retained
        // period named on the rejection.
        val rejected = parseActivationResponse(
            200,
            """{"valid":false,"reason":"deactivated","plan":"annual",""" +
                """"tier":"pro","expires_at":"2027-01-01T00:00:00.000Z",""" +
                """"cancel_at_period_end":true,""" +
                """"change_result":{"id":"chg_10","action":"cancel",""" +
                """"status":"applied"}}""",
        ) as ActivationOutcome.Rejected
        assertThat(rejected.plan).isEqualTo("annual")
        assertThat(rejected.serverExpiresAtMs).isEqualTo(1798761600000L)
        assertThat(rejected.cancelAtPeriodEnd).isTrue()
        assertThat(rejected.changeResult?.action).isEqualTo("cancel")
    }

    @Test
    fun `only remove confirms a pending cancel or refund`() {
        assertThat(isRemoveConfirmedAction("cancel")).isTrue()
        assertThat(isRemoveConfirmedAction("cancellation")).isTrue()
        assertThat(isRemoveConfirmedAction("refund")).isTrue()
        assertThat(isRemoveConfirmedAction("plan_change")).isFalse()
        assertThat(isRemoveConfirmedAction("upgrade")).isFalse()
        assertThat(isRemoveConfirmedAction(null)).isFalse()
    }

    private fun removeGrant(
        outcome: ActivationOutcome,
        fallbackPlan: String? = null,
        fallbackTier: String? = null,
        fallbackExpiresAtMs: Long? = null,
        fallbackCancel: Boolean = false,
    ) = cancelledGrantFromRemove(
        outcome = outcome,
        nowMs = 1_000_000L,
        fallbackPlan = fallbackPlan,
        fallbackTier = fallbackTier,
        fallbackExpiresAtMs = fallbackExpiresAtMs,
        fallbackCancelAtPeriodEnd = fallbackCancel,
    )

    private fun claimedRemove(
        plan: String? = "monthly",
        tier: String? = "pro",
        expiresAtMs: Long? = 2_000_000L,
        cancel: Boolean? = true,
        changeResult: LicenseChangeResult? = null,
    ) = ActivationOutcome.Claimed(
        refreshedKey = null,
        serverExpiresAtMs = expiresAtMs,
        grace = false,
        plan = plan,
        tier = tier,
        status = "active",
        cancelAtPeriodEnd = cancel,
        changeResult = changeResult,
    )

    @Test
    fun `remove confirming a cancellation retains the paid period`() {
        // Pending cancel applied by this Remove round.
        assertThat(
            removeGrant(
                claimedRemove(
                    cancel = null,
                    changeResult = LicenseChangeResult(
                        "chg_1",
                        "applied",
                        "cancel",
                    ),
                ),
            ),
        ).isEqualTo(CancelledSubscriptionGrant("monthly", "pro", 2_000_000L))
        // Already cancelled before Remove.
        assertThat(removeGrant(claimedRemove(tier = "cloud")))
            .isEqualTo(CancelledSubscriptionGrant("monthly", "cloud", 2_000_000L))
        // valid:false shape, annual.
        assertThat(
            removeGrant(
                ActivationOutcome.Rejected(
                    reason = "deactivated",
                    plan = "annual",
                    tier = "pro",
                    serverExpiresAtMs = 3_000_000L,
                    cancelAtPeriodEnd = true,
                ),
            ),
        ).isEqualTo(CancelledSubscriptionGrant("annual", "pro", 3_000_000L))
        // Server silent, but this phone already knew the
        // renewal was cancelled: fallbacks carry the period.
        assertThat(
            removeGrant(
                claimedRemove(plan = null, tier = null, expiresAtMs = null, cancel = null),
                fallbackPlan = "annual",
                fallbackTier = "cloud",
                fallbackExpiresAtMs = 4_000_000L,
                fallbackCancel = true,
            ),
        ).isEqualTo(CancelledSubscriptionGrant("annual", "cloud", 4_000_000L))
    }

    @Test
    fun `normal remove refund and blocked retain nothing`() {
        // Normal remove of an auto-renewing subscription.
        assertThat(removeGrant(claimedRemove(cancel = false))).isNull()
        // Server silence with no known cancellation: no guess.
        assertThat(removeGrant(claimedRemove(cancel = null))).isNull()
        // Refund applied by the Remove round.
        assertThat(
            removeGrant(
                claimedRemove(
                    changeResult = LicenseChangeResult(
                        "chg_2",
                        "applied",
                        "refund",
                    ),
                ),
            ),
        ).isNull()
        // Blocked verdicts (refunded / revoked / expired).
        for (reason in BLOCKED_REASONS) {
            assertThat(removeGrant(ActivationOutcome.Blocked(reason))).isNull()
        }
        // A change result that expired / was itself cancelled
        // applied nothing.
        for (status in listOf("expired", "cancelled", "failed")) {
            assertThat(
                removeGrant(
                    claimedRemove(
                        cancel = null,
                        changeResult = LicenseChangeResult(
                            "chg_3",
                            status,
                            "cancel",
                        ),
                    ),
                ),
            ).isNull()
        }
        // Lifetime, and a period already over, retain nothing.
        assertThat(removeGrant(claimedRemove(plan = "lifetime"))).isNull()
        assertThat(removeGrant(claimedRemove(expiresAtMs = 999_999L))).isNull()
        assertThat(removeGrant(ActivationOutcome.Unavailable)).isNull()
    }

    @Test
    fun `remove requires the server acknowledgement`() = runBlocking {
        var removedLocally = false
        val offline = removeKeyWithRelease(
            release = { ActivationOutcome.Unavailable },
            removeLocal = { removedLocally = true },
        )
        // Prompt state: needs connection, nothing removed.
        assertThat(offline).isEqualTo(RemoveKeyResult.NEEDS_CONNECTION)
        assertThat(removedLocally).isFalse()
        // Superseded/replaced: another phone holds the
        // activation, so Remove finalized nothing and the
        // local key must stay (Kristin 2026-12-22).
        for (reason in listOf("superseded", "replaced")) {
            removedLocally = false
            val result = removeKeyWithRelease(
                release = { ActivationOutcome.Blocked(reason) },
                removeLocal = { removedLocally = true },
            )
            assertThat(result).isEqualTo(RemoveKeyResult.SUPERSEDED)
            assertThat(removedLocally).isFalse()
        }
        // Any other definitive verdict acknowledges the
        // release: claimed, already blocked (refunded), or
        // unknown.
        for (verdict in listOf(
            claimed(),
            ActivationOutcome.Blocked("refunded"),
            ActivationOutcome.Rejected("unknown_key"),
        )) {
            removedLocally = false
            val result = removeKeyWithRelease(
                release = { verdict },
                removeLocal = { removedLocally = true },
            )
            assertThat(result).isEqualTo(RemoveKeyResult.REMOVED)
            assertThat(removedLocally).isTrue()
        }
    }
}
