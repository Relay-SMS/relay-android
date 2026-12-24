/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import android.content.Context
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant

/**
 * Server-checked free trial (Kristin 2026-12-23): one 7-day
 * trial per device, so uninstalling and reinstalling cannot
 * restart it. Starting the trial is the one brief internet
 * contact a Free install ever makes, and only when the user
 * taps to start it (onboarding or Settings → Relay Pro).
 * Continuing without Pro contacts nothing.
 *
 * Privacy: the Android ID is hashed on this device with a
 * domain separator and only the SHA-256 hex leaves the
 * phone. The server hashes it again before storing, keeps
 * only the hash plus the trial start/end dates, and stores
 * no IP address or account with the record. The raw device
 * ID never leaves the phone and cannot be recovered from
 * either hash.
 */
sealed interface TrialClaimOutcome {
    /** Trial running until [expiresAtMs] (original end on reinstall). */
    data class Active(val expiresAtMs: Long) : TrialClaimOutcome

    /** This device already had its trial and it has ended. */
    data object AlreadyUsed : TrialClaimOutcome

    /** No connection reached the server: nothing was started. */
    data object Offline : TrialClaimOutcome

    /** Server answered but could not start the trial. */
    data object ServerUnavailable : TrialClaimOutcome
}

/** SHA-256 hex of [value] with the trial domain separator. Pure. */
fun trialDeviceHash(androidId: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest("relay-trial-device-v1\u0000$androidId".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Reads one trial-claim response. Pure. */
fun parseTrialClaimResponse(
    statusCode: Int?,
    body: String?,
): TrialClaimOutcome {
    if (statusCode == null) return TrialClaimOutcome.Offline
    if (body == null || statusCode !in 200..299) {
        return TrialClaimOutcome.ServerUnavailable
    }
    val status = Regex(""""status"\s*:\s*"([^"]*)"""")
        .find(body)?.groupValues?.get(1)
    return when (status) {
        "active" -> {
            val expires = Regex(""""trial_expires_at"\s*:\s*"([^"]*)"""")
                .find(body)?.groupValues?.get(1)
            val expiresMs = expires?.let {
                runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
            }
            if (expiresMs != null) {
                TrialClaimOutcome.Active(expiresMs)
            } else {
                TrialClaimOutcome.ServerUnavailable
            }
        }
        "already_used" -> TrialClaimOutcome.AlreadyUsed
        else -> TrialClaimOutcome.ServerUnavailable
    }
}

object TrialActivationClient {

    private const val CLAIM_URL =
        "https://getrelaysms.com/api/licenses/trial-claim"
    private const val TIMEOUT_MS = 10_000
    private const val MAX_BODY_BYTES = 16 * 1024

    /**
     * Claims this device's trial. Blocking; call off the main
     * thread. [TrialClaimOutcome.Offline] when no connection reaches
     * the server and [TrialClaimOutcome.ServerUnavailable]
     * when it answers but cannot start the trial,
     * including a missing Android ID.
     */
    fun claim(context: Context): TrialClaimOutcome {
        val androidId = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ANDROID_ID,
            )
        }.getOrNull()
        if (androidId.isNullOrBlank()) {
            return TrialClaimOutcome.ServerUnavailable
        }
        return post(trialDeviceHash(androidId))
    }

    private fun post(deviceHash: String): TrialClaimOutcome =
        runCatching {
            val connection =
                URL(CLAIM_URL).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type",
                    "application/json",
                )
                connection.outputStream.use {
                    it.write(
                        """{"device_hash":"$deviceHash","platform":"android"}"""
                            .toByteArray(Charsets.UTF_8),
                    )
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
                        val chunk =
                            input.read(buffer, read, buffer.size - read)
                        if (chunk < 0) break
                        read += chunk
                    }
                    if (read > MAX_BODY_BYTES) {
                        null
                    } else {
                        String(buffer, 0, read, Charsets.UTF_8)
                    }
                }
                parseTrialClaimResponse(status, body)
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(TrialClaimOutcome.Offline)
}
