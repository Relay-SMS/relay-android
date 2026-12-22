/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import java.net.HttpURLConnection
import java.net.URL

/**
 * Server activation for the hub phone (Kristin 2026-12-17): the
 * phone connects to getrelaysms.com only when the user adds a
 * key, removes a key, or opens the Relay Pro screen, plus the
 * retry of an ack owed for a change the user started and,
 * only while a key is installed, one check every 30 days so
 * a shared or superseded license is caught (Kristin
 * 2026-12-18: routine pinging would rightly look bad in a
 * privacy app; no key installed, no check at all). Offline
 * activation of a signed key still works locally; the claim
 * lands on the next Pro-screen open or 30-day check. The server is what makes one
 * license mean one hub — a key claimed on another phone answers
 * `superseded` here, and revoked / refunded / replaced /
 * expired keys are refused even though they still verify
 * offline. That refusal is persisted (see [LicenseStore]) so
 * the key grants nothing until a re-activation claim succeeds
 * on this phone.
 *
 * Only the hub claims. A linked tablet / client (client mode)
 * inherits Pro from the hub over the device link and must
 * never claim a hub of its own — [LicenseActivationSync]
 * checks the mode before every request. A standalone tablet
 * is a hub and claims like a phone.
 *
 * What leaves the device, and nothing else: the license key
 * itself, a random per-install activation id (not a hardware
 * or account identifier; removing the key keeps it, wiping
 * the app resets it), the app version, the platform, and how
 * many devices are linked. No tracking beyond that.
 */

/** Why the server asks to be contacted. */
enum class ActivationIntent(val wire: String) {
    /** Claim this license for this install (may supersede another). */
    ACTIVATE("activate"),

    /** Re-check (Pro screen or 30-day); never steals it back. */
    CHECK("check"),

    /** The user removed the key here; release the claim. */
    REMOVE("remove"),

    /**
     * Explicit ack of a two-phase license change: this phone
     * applied its side first, and only this ack lets the
     * server finalize it. Cancellation and refund are never
     * acked this way — only the Remove round confirms those
     * (see [isRemoveConfirmedAction]).
     */
    ACK_CHANGE("ack_change"),
}

/** Reasons that persistently block the installed key. */
val BLOCKED_REASONS: Set<String> = setOf(
    "superseded",
    "replaced",
    "revoked",
    "refunded",
    "expired",
)

/** Reasons meaning the license now lives on another phone. */
val OTHER_PHONE_REASONS: Set<String> = setOf("superseded", "replaced")

/** One verify request. [deviceCount] null = omit the field. */
data class ActivationRequest(
    val licenseKey: String,
    val activationId: String,
    val appVersion: String,
    val deviceCount: Int?,
    val intent: ActivationIntent,
    /**
     * The last `sync_version` this phone applied, when known
     * (Kristin 2026-12-18): the server can tell at a glance
     * whether an upgrade / plan change / refund happened
     * since, and answer with a `refreshed_key` only when the
     * record actually moved. Null = omit (never synced, or
     * an older server that never named one).
     */
    val syncVersion: Long? = null,
    /** Two-phase change id being acked ([ACK_CHANGE] only). */
    val changeId: String? = null,
)

/** A server-prepared license change awaiting this phone's ack. */
data class PendingLicenseChange(
    val id: String,
    val action: String,
    val requiresDeactivation: Boolean,
    /** When a website cancel/refund request stops being
     *  finalizable by Remove (24 hours after it started);
     *  null when the server does not name one. */
    val expiresAtMs: Long? = null,
)

/** Final state of a two-phase change, as the server named it. */
data class LicenseChangeResult(
    val id: String,
    val status: String,
    /** What the change was (`cancel` / `refund` / …); null
     *  when an older server does not name it. On a Remove
     *  round this is how the phone tells a confirmed
     *  cancellation (paid period retained) from a refund
     *  (nothing retained). */
    val action: String? = null,
)

/**
 * Actions only Remove confirms (Kristin 2026-12-19): a
 * website cancellation or refund is prepared on the site
 * and instructed as Settings → Relay Pro → Remove, exactly
 * like a refund. Opening the Pro screen (or any check /
 * claim round) must never ack one of these — the explicit
 * Remove round is the confirmation. Every other prepared
 * action acks as before.
 */
fun isRemoveConfirmedAction(action: String?): Boolean {
    val normalized = action?.lowercase() ?: return false
    return normalized.contains("cancel") || normalized.contains("refund")
}

/** What one verify round means for the installed key. */
sealed interface ActivationOutcome {
    /**
     * The server accepts this install's claim. [refreshedKey]
     * is a fresh signed key to store in place of the presented
     * one (renewal pickup, or a legacy `RLY-…` key exchanged
     * for a signed one); [serverExpiresAtMs] is the record's
     * expiry, which may run past the presented key's.
     */
    data class Claimed(
        val refreshedKey: String?,
        val serverExpiresAtMs: Long?,
        val grace: Boolean,
        /** Plan the server named (`annual` / `monthly` / …),
         *  for the activated card's label; null if unnamed. */
        val plan: String? = null,
        /** Tier the server named (`pro` / `cloud`); null if
         *  unnamed or not a tier we sell. An upgrade that
         *  changes tier arrives with a [refreshedKey] carrying
         *  the new signed claim — this field alone never
         *  grants, it only tells the store a change happened. */
        val tier: String? = null,
        /** Record status the server named (`active` / `grace`
         *  / …); null if unnamed. */
        val status: String? = null,
        /** The record's `sync_version`: bumped by the server
         *  whenever the license changes (upgrade, plan change,
         *  refund, replacement), so a newer value than the one
         *  stored means "apply what this answer carries".
         *  Null when the server does not name one. */
        val syncVersion: Long? = null,
        /** Prepared change this phone must apply + ack before
         *  the server finalizes it; null when none is waiting. */
        val pendingChange: PendingLicenseChange? = null,
        val changeResult: LicenseChangeResult? = null,
        /** Renewal cancelled; paid period still runs. Null
         *  when an older server does not name it, so the last
         *  known state is kept rather than guessed. */
        val cancelAtPeriodEnd: Boolean? = null,
    ) : ActivationOutcome

    /** Refused for a [BLOCKED_REASONS] reason: persist it. */
    data class Blocked(
        val reason: String,
        val syncVersion: Long? = null,
        val changeResult: LicenseChangeResult? = null,
    ) : ActivationOutcome

    /**
     * Refused for another reason (unknown key, bad signature).
     * Not persisted as a block: a signed key that verifies
     * offline keeps working, a legacy key simply never grants.
     * The record fields ride along because a Remove round
     * that confirms a cancellation may answer `valid:false`
     * (the activation is gone) while still naming the
     * cancelled plan and its paid expiry — that retained
     * period is read from here, never guessed.
     */
    data class Rejected(
        val reason: String?,
        val plan: String? = null,
        val tier: String? = null,
        val serverExpiresAtMs: Long? = null,
        val cancelAtPeriodEnd: Boolean? = null,
        val changeResult: LicenseChangeResult? = null,
    ) : ActivationOutcome

    /** No usable answer (offline, 429, 5xx): change nothing. */
    data object Unavailable : ActivationOutcome
}

/** HTTP 429 — no named constant on [HttpURLConnection]. */
private const val HTTP_TOO_MANY_REQUESTS: Int = 429

/** Floor between explicit Pro-screen rounds (double-entry guard). */
const val ACTIVATION_MIN_INTERVAL_MS: Long = 5L * 1000

/**
 * The one routine check (Kristin 2026-12-18): while a key is
 * installed, re-check once every 30 days so a license shared
 * or claimed on another phone is caught here. No key, no
 * check.
 */
const val ACTIVATION_MONTHLY_CHECK_INTERVAL_MS: Long =
    30L * 24 * 60 * 60 * 1000

/** Backoff between retries of a due 30-day check that failed. */
const val ACTIVATION_MONTHLY_RETRY_INTERVAL_MS: Long =
    24L * 60 * 60 * 1000

/** Floor between retries of a two-phase change ack. */
const val PENDING_CHANGE_ACK_RETRY_MS: Long = 15L * 1000

/**
 * Whether this moment should contact the server, and with
 * which intent. Pure. Only three things ever do (Kristin
 * 2026-12-18): [explicit] — the user opened the Relay Pro
 * screen (adding and removing a key call the server
 * directly, not through here); a pending change ack owed
 * for a change the user started on the website, which may
 * retry on app resume / network regain until it lands; and
 * the 30-day check, only while a key is installed, so a
 * shared, superseded, revoked or refunded license is
 * caught even if the Pro screen is never opened again. No
 * key installed means no check at all. A blocked key is
 * never re-checked — only the user re-activating here may
 * claim it back, so a check can never silently steal or
 * unblock. A pending claim (activated offline) claims on
 * the next explicit or 30-day round. A due 30-day check
 * that fails (offline) retries at most daily until it
 * lands, then the month restarts.
 */
fun activationDue(
    hasKey: Boolean,
    blockedReason: String?,
    claimPending: Boolean,
    lastAttemptMs: Long,
    lastCheckMs: Long,
    nowMs: Long,
    explicit: Boolean,
    pendingChangeAck: Boolean = false,
): ActivationIntent? {
    // An ack owed for a change this phone already applied
    // must retry even though the key now reads blocked, or
    // the server could time the intent out under it. (A
    // pending cancellation / refund is never stored as an
    // ack owed — only Remove confirms those.)
    return when {
        !hasKey -> null
        pendingChangeAck ->
            if (nowMs - lastAttemptMs >= PENDING_CHANGE_ACK_RETRY_MS) {
                ActivationIntent.ACK_CHANGE
            } else {
                null
            }
        blockedReason != null -> null
        explicit && nowMs - lastAttemptMs <
            ACTIVATION_MIN_INTERVAL_MS -> null
        explicit ->
            if (claimPending) {
                ActivationIntent.ACTIVATE
            } else {
                ActivationIntent.CHECK
            }
        nowMs - lastCheckMs <
            ACTIVATION_MONTHLY_CHECK_INTERVAL_MS -> null
        nowMs - lastAttemptMs <
            ACTIVATION_MONTHLY_RETRY_INTERVAL_MS -> null
        claimPending -> ActivationIntent.ACTIVATE
        else -> ActivationIntent.CHECK
    }
}

/**
 * Whether a [ActivationOutcome.Claimed.refreshedKey] replaces
 * the installed key (Kristin 2026-12-18): yes when the license
 * actually changed — plan, tier or expiry moved, the server's
 * `sync_version` advanced past the one stored, or the
 * installed key has no signed claims of its own (a legacy
 * `RLY-…` key being exchanged). A refreshed key that changes
 * nothing is not stored, so a routine check never churns the
 * installed key. Pure; [refreshedTier] / [refreshedExpiresAtMs]
 * are the refreshed key's verified claims.
 */
fun shouldStoreRefreshedKey(
    currentTier: String?,
    currentExpiresAtMs: Long?,
    currentPlan: String?,
    storedSyncVersion: Long?,
    outcome: ActivationOutcome.Claimed,
    refreshedTier: String,
    refreshedExpiresAtMs: Long?,
): Boolean {
    val serverVersion = outcome.syncVersion
    val versionAdvanced = serverVersion != null &&
        (storedSyncVersion == null || serverVersion > storedSyncVersion)
    return currentTier == null ||
        refreshedTier != currentTier ||
        refreshedExpiresAtMs != currentExpiresAtMs ||
        (outcome.plan != null && outcome.plan != currentPlan) ||
        (outcome.tier != null && outcome.tier != currentTier) ||
        versionAdvanced
}

/**
 * Whether a REMOVE round was acknowledged by the server
 * (Kristin 2026-12-18): any definitive verdict counts — the
 * claim was released, or the record is already blocked /
 * unknown so there is nothing left to release. Only
 * [ActivationOutcome.Unavailable] (offline, 429, 5xx) means
 * the server never heard, and the key must stay installed
 * here until it does: no silent offline removal, or the
 * site would keep showing this phone as the active hub.
 * A superseded/replaced verdict is also NOT a release
 * acknowledgement (Kristin 2026-12-22): another phone holds
 * the activation, so this Remove finalized nothing and must
 * not silently delete the local key or any retained grant.
 */
fun releaseAcknowledged(outcome: ActivationOutcome): Boolean =
    outcome != ActivationOutcome.Unavailable &&
        !(
            outcome is ActivationOutcome.Blocked &&
                outcome.reason in OTHER_PHONE_REASONS
            )

/**
 * The paid period retained after a Remove round confirms a
 * monthly/annual cancellation (Kristin 2026-12-19): the key
 * and activation are removed, Pro stays until [expiresAtMs].
 */
data class CancelledSubscriptionGrant(
    val plan: String,
    val tier: String,
    val expiresAtMs: Long,
)

private data class RemoveVerdictFields(
    val plan: String?,
    val tier: String?,
    val expiresAtMs: Long?,
    val cancelAtPeriodEnd: Boolean?,
    val changeResult: LicenseChangeResult?,
)

/** Change-result statuses meaning the change was applied. */
private val APPLIED_CHANGE_STATUSES: Set<String> = setOf(
    "applied",
    "completed",
    "confirmed",
    "finalized",
    "success",
    "succeeded",
    "done",
)

/**
 * Whether an acknowledged Remove round retains the paid
 * period, and on what terms (Kristin 2026-12-19). Pure.
 *
 * Retained only when the server says this is a cancelled
 * monthly/annual subscription with a future expiry: a
 * pending cancellation the Remove just applied
 * (`change_result` naming a cancel action as applied), an
 * already-cancelled record (`cancel_at_period_end` true),
 * or — when the server is silent on both — a cancellation
 * this phone already knew about from an earlier verdict.
 * The server's plan / tier / expiry win; the fallbacks are
 * what this phone last knew about the installed key.
 *
 * Never retained for a normal remove (the server names
 * `cancel_at_period_end` false), a refund (change action
 * or blocked reason), any blocked verdict, or an expiry
 * already past. No grant is ever guessed from silence
 * alone: without a server word or a previously confirmed
 * cancellation, Remove means Pro is gone now.
 */
fun cancelledGrantFromRemove(
    outcome: ActivationOutcome,
    nowMs: Long,
    fallbackPlan: String?,
    fallbackTier: String?,
    fallbackExpiresAtMs: Long?,
    fallbackCancelAtPeriodEnd: Boolean,
): CancelledSubscriptionGrant? {
    // The record fields the verdict carries, if any. A
    // blocked verdict, no answer, or a refund / blocked
    // reason in rejected clothing retains nothing.
    val fields = when (outcome) {
        is ActivationOutcome.Claimed -> RemoveVerdictFields(
            outcome.plan,
            outcome.tier,
            outcome.serverExpiresAtMs,
            outcome.cancelAtPeriodEnd,
            outcome.changeResult,
        )
        is ActivationOutcome.Rejected ->
            if (outcome.reason in BLOCKED_REASONS) {
                null
            } else {
                RemoveVerdictFields(
                    outcome.plan,
                    outcome.tier,
                    outcome.serverExpiresAtMs,
                    outcome.cancelAtPeriodEnd,
                    outcome.changeResult,
                )
            }
        is ActivationOutcome.Blocked,
        ActivationOutcome.Unavailable,
        -> null
    }
    val plan = fields?.plan
    val tier = fields?.tier
    val expiresAtMs = fields?.expiresAtMs
    val cancelAtPeriodEnd = fields?.cancelAtPeriodEnd
    val changeResult = fields?.changeResult
    val action = changeResult?.action?.lowercase()
    val pendingCancelApplied = action != null &&
        action.contains("cancel") &&
        changeResult?.status?.lowercase() in APPLIED_CHANGE_STATUSES
    val cancelled = fields != null &&
        action?.contains("refund") != true &&
        when {
            pendingCancelApplied -> true
            cancelAtPeriodEnd != null -> cancelAtPeriodEnd
            else -> fallbackCancelAtPeriodEnd
        }
    val grantPlan = plan ?: fallbackPlan
    val grantExpiresAtMs = expiresAtMs ?: fallbackExpiresAtMs
    val retained = cancelled &&
        (grantPlan == "monthly" || grantPlan == "annual") &&
        grantExpiresAtMs != null &&
        grantExpiresAtMs > nowMs
    return if (retained && grantPlan != null && grantExpiresAtMs != null) {
        CancelledSubscriptionGrant(
            plan = grantPlan,
            tier = tier ?: fallbackTier
                ?: com.relay.sms.domain.licensing.TIER_PRO,
            expiresAtMs = grantExpiresAtMs,
        )
    } else {
        null
    }
}

/** How a remove-key attempt ended, for the screen's state. */
enum class RemoveKeyResult {
    /** Server acknowledged; the key was removed locally. */
    REMOVED,

    /**
     * The server could not be reached, so nothing was
     * removed. The screen prompts the user to turn the
     * internet on / open a connection and retry — the only
     * moment this flow ever prompts (behind the scenes
     * otherwise).
     */
    NEEDS_CONNECTION,

    /** No key was installed; nothing to do. */
    NO_KEY,

    /** Another phone holds the activation; nothing removed. */
    SUPERSEDED,
}

/**
 * Remove-key, server first (Kristin 2026-12-18): [release]
 * asks the server to release the claim and [removeLocal]
 * runs only after that acknowledgement, handed the verdict
 * so it can retain the paid period when the round confirms
 * a cancellation (Kristin 2026-12-19). Pure ordering, so
 * the requires-ack rule is unit-tested without Android.
 */
suspend fun removeKeyWithRelease(
    release: suspend () -> ActivationOutcome,
    removeLocal: (ActivationOutcome) -> Unit,
): RemoveKeyResult {
    val outcome = release()
    if (outcome is ActivationOutcome.Blocked &&
        outcome.reason in OTHER_PHONE_REASONS
    ) {
        return RemoveKeyResult.SUPERSEDED
    }
    if (!releaseAcknowledged(outcome)) {
        return RemoveKeyResult.NEEDS_CONNECTION
    }
    removeLocal(outcome)
    return RemoveKeyResult.REMOVED
}

/** The request body. Hand-built: flat JSON, no dependency. */
fun activationRequestJson(request: ActivationRequest): String {
    val fields = mutableListOf(
        "\"license_key\":${jsonString(request.licenseKey)}",
        "\"activation_id\":${jsonString(request.activationId)}",
        "\"app_version\":${jsonString(request.appVersion)}",
        "\"platform\":\"android\"",
    )
    if (request.deviceCount != null) {
        fields += "\"device_count\":${request.deviceCount}"
    }
    if (request.syncVersion != null) {
        fields += "\"sync_version\":${request.syncVersion}"
    }
    if (request.changeId != null) {
        fields += "\"change_id\":${jsonString(request.changeId)}"
    }
    fields += "\"intent\":${jsonString(request.intent.wire)}"
    return fields.joinToString(",", "{", "}")
}

private fun jsonString(value: String): String = buildString {
    append('"')
    for (char in value) {
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char < ' ') {
                append("\\u%04x".format(char.code))
            } else {
                append(char)
            }
        }
    }
    append('"')
}

/**
 * Reads one verify response. The endpoint answers 200 with
 * `{valid, plan, status, expires_at, tier, sync_version?,
 * reason?, refreshed_key?}` for both accepts and refusals;
 * transport failures, 429 and 5xx are
 * [ActivationOutcome.Unavailable] so an offline or
 * rate-limited phone keeps whatever it had — a settled claim
 * keeps working offline between checks, and only a server
 * verdict (refunded / revoked / …) ever blocks it. An
 * expired record may arrive as `status:"expired"` with no
 * reason field, so status is read as a reason too.
 */
fun parseActivationResponse(statusCode: Int?, body: String?): ActivationOutcome {
    if (statusCode == null || body == null) return ActivationOutcome.Unavailable
    if (statusCode == HTTP_TOO_MANY_REQUESTS ||
        statusCode >= HttpURLConnection.HTTP_INTERNAL_ERROR
    ) {
        return ActivationOutcome.Unavailable
    }
    // Top-level fields are read with the nested change
    // objects stripped, so a `change_result` status can
    // never be mistaken for the record status (or its plan
    // for the record plan) whatever order the server emits.
    // A record field the top level omits may still be named
    // inside `change_result` on a Remove round; that is the
    // fallback, never the first read.
    val top = body
        .replace(Regex(""""pending_change"\s*:\s*\{[^}]*\}"""), "")
        .replace(Regex(""""change_result"\s*:\s*\{[^}]*\}"""), "")
    val valid = Regex(""""valid"\s*:\s*(true|false)""").find(top)
        ?.groupValues?.get(1)?.toBooleanStrictOrNull()
    val reason = jsonField(top, "reason")
    val status = jsonField(top, "status")
    val blocking = listOfNotNull(reason, status).firstOrNull { it in BLOCKED_REASONS }
    val pendingChange = parsePendingChange(body)
    val changeResult = parseChangeResult(body)
    val syncVersion = Regex(""""sync_version"\s*:\s*(\d+)""")
        .find(top)?.groupValues?.get(1)?.toLongOrNull()
    val rawPlan = jsonField(top, "plan")
        ?: nestedJsonField(body, "change_result", "plan")
    val plan = rawPlan
        ?.takeIf { it in com.relay.sms.domain.licensing.LICENSE_PLANS }
    val rawTier = jsonField(top, "tier")
        ?: nestedJsonField(body, "change_result", "tier")
    val tier = rawTier?.takeIf {
        it == com.relay.sms.domain.licensing.TIER_PRO ||
            it == com.relay.sms.domain.licensing.TIER_CLOUD
    }
    val rawExpiresAt = jsonField(top, "expires_at")
        ?: nestedJsonField(body, "change_result", "expires_at")
    val serverExpiresAtMs = rawExpiresAt
        ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
    val cancelAtPeriodEnd = Regex(
        """"cancel_at_period_end"\s*:\s*(true|false)""",
    ).find(top)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        ?: Regex(""""cancel_at_period_end"\s*:\s*(true|false)""")
            .find(
                Regex(""""change_result"\s*:\s*\{([^}]*)\}""")
                    .find(body)?.groupValues?.get(1) ?: "",
            )?.groupValues?.get(1)?.toBooleanStrictOrNull()
    return when {
        blocking != null -> ActivationOutcome.Blocked(
            blocking,
            syncVersion = syncVersion,
            changeResult = changeResult,
        )
        valid == true -> ActivationOutcome.Claimed(
            refreshedKey = jsonField(top, "refreshed_key"),
            serverExpiresAtMs = serverExpiresAtMs,
            grace = status == "grace",
            plan = plan,
            tier = tier,
            status = status,
            syncVersion = syncVersion,
            pendingChange = pendingChange,
            changeResult = changeResult,
            cancelAtPeriodEnd = cancelAtPeriodEnd,
        )
        valid == false -> ActivationOutcome.Rejected(
            reason ?: status,
            plan = plan,
            tier = tier,
            serverExpiresAtMs = serverExpiresAtMs,
            cancelAtPeriodEnd = cancelAtPeriodEnd,
            changeResult = changeResult,
        )
        // No verdict in the body: a 4xx is a refusal we cannot
        // name, anything else is no answer at all. Neither
        // blocks a key that verifies offline.
        statusCode in 400..499 -> ActivationOutcome.Rejected(
            reason ?: status,
            plan = plan,
            tier = tier,
            serverExpiresAtMs = serverExpiresAtMs,
            cancelAtPeriodEnd = cancelAtPeriodEnd,
            changeResult = changeResult,
        )
        else -> ActivationOutcome.Unavailable
    }
}

private fun nestedJsonField(body: String, objectName: String, name: String): String? {
    val obj = Regex(""""$objectName"\s*:\s*\{([^}]*)\}""")
        .find(body)?.groupValues?.get(1) ?: return null
    return jsonField(obj, name)
}

private fun parsePendingChange(body: String): PendingLicenseChange? {
    val id = nestedJsonField(body, "pending_change", "id") ?: return null
    val action = nestedJsonField(body, "pending_change", "action") ?: return null
    return PendingLicenseChange(
        id = id,
        action = action,
        requiresDeactivation = Regex(
            """"requires_deactivation"\s*:\s*true""",
        ).containsMatchIn(body) || action == "refund",
        expiresAtMs = nestedJsonField(body, "pending_change", "expires_at")
            ?.let {
                runCatching {
                    java.time.Instant.parse(it).toEpochMilli()
                }.getOrNull()
            },
    )
}

private fun parseChangeResult(body: String): LicenseChangeResult? {
    val id = nestedJsonField(body, "change_result", "id") ?: return null
    val status = nestedJsonField(body, "change_result", "status") ?: return null
    return LicenseChangeResult(
        id = id,
        status = status,
        action = nestedJsonField(body, "change_result", "action"),
    )
}

private fun jsonField(body: String, name: String): String? =
    Regex(""""$name"\s*:\s*"([^"]*)"""").find(body)?.groupValues?.get(1)
        ?.takeIf { it.isNotBlank() }

/**
 * The one network call. Plain [HttpURLConnection] like the
 * sticker catalog; a short timeout because activation must
 * never hang the Pro screen — offline is a normal outcome,
 * not an error.
 */
object LicenseActivationClient {

    private const val VERIFY_URL = "https://getrelaysms.com/api/licenses/verify"
    private const val TIMEOUT_MS = 10_000
    private const val MAX_BODY_BYTES = 64 * 1024

    /** Posts [request]; [ActivationOutcome.Unavailable] on any failure. */
    fun post(request: ActivationRequest): ActivationOutcome = runCatching {
        val connection = URL(VERIFY_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use {
                it.write(activationRequestJson(request).toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val body = stream?.use { input ->
                val buffer = ByteArray(MAX_BODY_BYTES + 1)
                var read = 0
                while (read < buffer.size) {
                    val chunk = input.read(buffer, read, buffer.size - read)
                    if (chunk < 0) break
                    read += chunk
                }
                if (read > MAX_BODY_BYTES) {
                    null
                } else {
                    String(buffer, 0, read, Charsets.UTF_8)
                }
            }
            parseActivationResponse(status, body)
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(ActivationOutcome.Unavailable)
}
