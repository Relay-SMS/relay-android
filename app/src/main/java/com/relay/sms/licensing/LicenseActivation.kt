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
 * phone connects to getrelaysms.com at the moment a key is
 * activated and claims the license for this install; offline
 * activation of a signed key still works locally and the claim
 * is retried opportunistically. The server is what makes one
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

    /** Re-check an existing claim; never steals it back. */
    CHECK("check"),

    /** The user removed the key here; release the claim. */
    REMOVE("remove"),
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
)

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
    ) : ActivationOutcome

    /** Refused for a [BLOCKED_REASONS] reason: persist it. */
    data class Blocked(val reason: String) : ActivationOutcome

    /**
     * Refused for another reason (unknown key, bad signature).
     * Not persisted as a block: a signed key that verifies
     * offline keeps working, a legacy key simply never grants.
     */
    data class Rejected(val reason: String?) : ActivationOutcome

    /** No usable answer (offline, 429, 5xx): change nothing. */
    data object Unavailable : ActivationOutcome
}

/** HTTP 429 — no named constant on [HttpURLConnection]. */
private const val HTTP_TOO_MANY_REQUESTS: Int = 429

/** How long a successful claim is trusted before a re-check. */
const val ACTIVATION_CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

/** Minimum gap between opportunistic retries of a pending claim. */
const val ACTIVATION_RETRY_INTERVAL_MS: Long = 15L * 60 * 1000

/** Floor between any two rounds, even forced (Pro screen entry). */
const val ACTIVATION_MIN_INTERVAL_MS: Long = 60L * 1000

/**
 * Whether a foreground moment should contact the server, and
 * with which intent. Pure. A blocked key is never re-checked
 * automatically — only the user re-activating here may claim
 * it back, so a check can never silently steal or unblock.
 * A pending claim (activated offline) retries on the short
 * interval; a settled claim re-checks daily; [force] (the
 * Pro screen) re-checks now, still floored so opening the
 * screen repeatedly cannot hammer the endpoint.
 */
fun activationDue(
    hasKey: Boolean,
    blockedReason: String?,
    claimPending: Boolean,
    lastAttemptMs: Long,
    lastCheckMs: Long,
    nowMs: Long,
    force: Boolean,
): ActivationIntent? {
    if (!hasKey || blockedReason != null) return null
    if (nowMs - lastAttemptMs < ACTIVATION_MIN_INTERVAL_MS) return null
    return when {
        claimPending && nowMs - lastAttemptMs >= ACTIVATION_RETRY_INTERVAL_MS ->
            ActivationIntent.ACTIVATE
        force -> if (claimPending) ActivationIntent.ACTIVATE else ActivationIntent.CHECK
        nowMs - lastCheckMs >= ACTIVATION_CHECK_INTERVAL_MS ->
            ActivationIntent.CHECK
        else -> null
    }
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
 * `{valid, plan, status, expires_at, tier, reason?,
 * refreshed_key?}` for both accepts and refusals; transport
 * failures, 429 and 5xx are [ActivationOutcome.Unavailable]
 * so an offline or rate-limited phone keeps whatever it had.
 * An expired record may arrive as `status:"expired"` with no
 * reason field, so status is read as a reason too.
 */
fun parseActivationResponse(statusCode: Int?, body: String?): ActivationOutcome {
    if (statusCode == null || body == null) return ActivationOutcome.Unavailable
    if (statusCode == HTTP_TOO_MANY_REQUESTS ||
        statusCode >= HttpURLConnection.HTTP_INTERNAL_ERROR
    ) {
        return ActivationOutcome.Unavailable
    }
    val valid = Regex(""""valid"\s*:\s*(true|false)""").find(body)
        ?.groupValues?.get(1)?.toBooleanStrictOrNull()
    val reason = jsonField(body, "reason")
    val status = jsonField(body, "status")
    val blocking = listOfNotNull(reason, status).firstOrNull { it in BLOCKED_REASONS }
    return when {
        blocking != null -> ActivationOutcome.Blocked(blocking)
        valid == true -> ActivationOutcome.Claimed(
            refreshedKey = jsonField(body, "refreshed_key"),
            serverExpiresAtMs = jsonField(body, "expires_at")
                ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() },
            grace = status == "grace",
            plan = jsonField(body, "plan")
                ?.takeIf { it in com.relay.sms.domain.licensing.LICENSE_PLANS },
        )
        valid == false -> ActivationOutcome.Rejected(reason ?: status)
        // No verdict in the body: a 4xx is a refusal we cannot
        // name, anything else is no answer at all. Neither
        // blocks a key that verifies offline.
        statusCode in 400..499 -> ActivationOutcome.Rejected(reason ?: status)
        else -> ActivationOutcome.Unavailable
    }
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
