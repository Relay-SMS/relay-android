/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.crashlog

import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Local-only error log — the on-disk format of a crash report.
 *
 * File name: `crash-<epochmillis>-<CrashType>.txt`. The crash type
 * rides in the name so the list screen never has to open a file to
 * show it; the timestamp sorts the files newest-first. The type is
 * sanitized to filename-safe characters on write.
 *
 * File body: a metadata header, a blank line, then the full stack
 * trace (causes included). The header carries build/device metadata
 * only — no user data. One caveat, stated rather than hidden: an
 * exception's *message* is part of its stack trace, and a message
 * could in principle quote a value from the crashing call. The
 * detail screen shows the full text before the user shares or
 * copies anything, so nothing leaves the device unseen.
 *
 * A second body kind exists for sessions that died WITHOUT an
 * exception ([formatUnexpectedStop]): same metadata header, then
 * what the session marker knew (exit reason, session times, last
 * screen, sync state) instead of a stack trace.
 *
 * A third body kind exists for non-fatal failures recorded
 * deliberately ([formatDiagnostic]): a short header naming the
 * caller-supplied tag, then the full stack trace. No build/device
 * header — the entry carries the exception chain, which is the
 * diagnostic payload — and the header says "diagnostic", not
 * "crash report", so the detail screen never presents a
 * survived failure as a crash.
 *
 * Pure JVM — no Android calls — so everything here is unit-tested
 * on plain JVM.
 */
object CrashReportFormatter {

    private val FILE_NAME = Regex("""^crash-(\d+)-(.+)\.txt$""")

    /** Characters outside this set are replaced with '_' in file names. */
    private val SAFE_TYPE = Regex("""[^A-Za-z0-9._$-]""")

    /**
     * The crash type of an "unexpected stop" entry — a session
     * that died without a Java exception (see
     * [formatUnexpectedStop]). The Error log screen maps it to a
     * localized title; the file name carries this stable
     * identifier, never the localized wording.
     */
    const val UNEXPECTED_STOP_TYPE: String = "UnexpectedStop"

    /**
     * The file name for a report. [crashType] is the exception's
     * simple name; anything filename-unsafe in it becomes '_'.
     */
    fun fileNameFor(timestampMillis: Long, crashType: String): String {
        // Fast path without the regex: tags and exception names
        // are already filename-safe, and this runs per diagnostic
        // write (the ANR stack sat in the regex matcher).
        val safeType = if (crashType.all { it.isLetterOrDigit() || it in "._$-" }) {
            crashType
        } else {
            crashType.replace(SAFE_TYPE, "_")
        }.ifBlank { "Unknown" }
        return "crash-$timestampMillis-$safeType.txt"
    }

    /**
     * Parses a file name back into a summary, or null when the name
     * is not a report file (stray files in the directory are ignored
     * by the store, never shown).
     */
    fun parseFileName(name: String): CrashReportSummary? {
        val match = FILE_NAME.matchEntire(name) ?: return null
        val timestampMillis = match.groupValues[1].toLongOrNull() ?: return null
        return CrashReportSummary(
            id = name,
            timestampMillis = timestampMillis,
            crashType = match.groupValues[2],
        )
    }

    /**
     * The full report text: metadata header, a blank line, then the
     * stack trace with its causes (what `Throwable.printStackTrace`
     * writes).
     */
    fun format(metadata: CrashMetadata, throwable: Throwable): String {
        return buildString {
            appendLine("Relay crash report")
            appendLine("Date: ${formatDate(metadata.timestampMillis)}")
            appendLine("App version: ${metadata.appVersion} (${metadata.buildType})")
            appendLine("Android: ${metadata.androidRelease} (API ${metadata.androidSdk})")
            appendLine("Device: ${metadata.deviceModel}")
            appendLine("Exception: ${throwable.javaClass.name}")
            appendLine()
            append(stackTrace(throwable))
        }
    }

    /**
     * The body of a diagnostic entry: a non-fatal failure recorded
     * deliberately in the error log (see
     * [com.relay.sms.e2e.E2eFailureRecorder]). The header names
     * the caller's [tag] and the exception class, then the full
     * stack trace with its causes — the chain is the diagnostic
     * payload, so the wrapper and the failure it wraps both show.
     *
     * Phone numbers are stripped from the whole entry
     * ([stripNumbers]): diagnostic messages historically
     * named the peer address ("sent to …", "received from
     * …"), and the log is exactly what a user pastes to
     * support or shares in a screenshot, so a contact's
     * number must not ride along (Kristin, 2026-12-29).
     * Sanitizing here, at the one formatter every
     * diagnostic writer shares, covers future writers too.
     * Entries already on a device keep their old text;
     * only new entries are stripped.
     */
    fun formatDiagnostic(tag: String, timestampMillis: Long, throwable: Throwable): String {
        return stripNumbers(
            buildString {
                appendLine("Relay diagnostic — $tag")
                appendLine("Date: ${formatDate(timestampMillis)}")
                appendLine("Exception: ${throwable.javaClass.name}")
                appendLine()
                append(stackTrace(throwable))
            },
        )
    }

    // Phone-number shapes, most specific first. Each is
    // anchored so diagnostic numbers that are not phone
    // numbers survive: ages (lastPacketAgeSec=22899),
    // counts (chars=160), codes (code 701), and the ISO
    // date header (2026-12-30T04:43:05.923Z) match none
    // of these.
    private val INTERNATIONAL_NUMBER =
        Regex("""\+\d[\d\s().-]{6,}\d""")
    private val PARENTHESIZED_NUMBER =
        Regex("""\(\d{3}\)\s?\d{3}[-.\s]\d{4}\b""")
    private val SEPARATED_NUMBER =
        Regex("""\b\d{3}[-.\s]\d{3}[-.\s]\d{4}\b""")
    private val BARE_LONG_NUMBER = Regex("""\b\d{10,15}\b""")

    // Short codes and other 5-9 digit addresses only in
    // address position ("from 69525", "sent to 69525",
    // "refused for 69525"), so a bare age or count of the
    // same length elsewhere is never stripped.
    private val ADDRESSED_SHORT_NUMBER =
        Regex("""\b(from|to|for) \+?\d{5,9}\b""")

    private val IPV4_ADDRESS =
        Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")

    /**
     * Replaces phone numbers (and IPv4 addresses, which
     * identify a network the same way) with `[number]` /
     * `[address]`. Pure and total: safe on any diagnostic
     * text, including stack traces.
     */
    fun stripNumbers(text: String): String = text
        .replace(INTERNATIONAL_NUMBER, "[number]")
        .replace(PARENTHESIZED_NUMBER, "[number]")
        .replace(SEPARATED_NUMBER, "[number]")
        .replace(BARE_LONG_NUMBER, "[number]")
        .replace(ADDRESSED_SHORT_NUMBER, "$1 [number]")
        .replace(IPV4_ADDRESS, "[address]")

    /** What `Throwable.printStackTrace` writes, causes included. */
    private fun stackTrace(throwable: Throwable): String =
        StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()

    /**
     * The body of an "unexpected stop" entry: a session that died
     * without a Java exception, so there is no stack trace — the
     * entry carries what the session marker knew instead (see
     * [SessionMarker]). The header date is the death time, which
     * the caller sets as [CrashMetadata.timestampMillis] (the exit
     * record's time when there is one, else the marker's
     * last-alive time). [exitReason] is the system's reason, or
     * null below API 30 / when the system kept no record.
     */
    fun formatUnexpectedStop(
        metadata: CrashMetadata,
        marker: SessionMarker,
        exitReason: SessionExitReason?,
    ): String {
        return buildString {
            appendLine("App stopped unexpectedly (no crash recorded)")
            appendLine("Date: ${formatDate(metadata.timestampMillis)}")
            appendLine("App version: ${metadata.appVersion} (${metadata.buildType})")
            appendLine("Android: ${metadata.androidRelease} (API ${metadata.androidSdk})")
            appendLine("Device: ${metadata.deviceModel}")
            appendLine("Exit reason: ${exitReason?.displayName ?: "unknown"}")
            appendLine("Session started: ${formatDate(marker.sessionStartMillis)}")
            appendLine("Last alive: ${formatDate(marker.lastAliveMillis)}")
            appendLine("Foreground: ${if (marker.foreground) "yes" else "no"}")
            appendLine("Last screen: ${marker.screen ?: "unknown"}")
            appendLine("Sync state: ${marker.syncState ?: "unknown"}")
            appendLine()
            appendLine(
                "No Java exception was recorded for this session: the process died without " +
                    "throwing (a freeze, a system kill, or a native crash).",
            )
        }
    }

    /** One timestamp in the header format (UTC, ISO-like). Shared by both report kinds. */
    private fun formatDate(timestampMillis: Long): String {
        return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(timestampMillis))
    }
}
