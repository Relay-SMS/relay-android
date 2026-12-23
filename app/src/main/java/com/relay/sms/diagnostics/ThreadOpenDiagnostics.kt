/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-open diagnostics (Kristin 2026-12-14: opening an HD
 * thread is sometimes laggy/glitchy; the desktop scroll
 * diagnostics proved the pattern, so mobile gets the same).
 *
 * Toggle-only, default OFF (Settings → Advanced → "Thread
 * diagnostics"): nothing is recorded while it is off, and
 * flipping it takes effect at once — every writer reads the
 * flag live. While on, each thread open appends a handful of
 * timing lines (ViewModel start, conversation row, first
 * message window with media counts, first frame, and a
 * 5-second frame-gap summary) to a bounded local ring: the
 * last [MAX_LINES] lines, kept in SharedPreferences on this
 * device only, shown under the Error log with the existing
 * Copy all / Clear all. Nothing uploads, ever.
 *
 * Privacy: timings and counts only. Never message text, phone
 * numbers, contact names, file names, or URIs. The
 * conversation id is an opaque local row number.
 *
 * SharedPreferences like [com.relay.sms.crashlog.CrashLogSettings]:
 * the flag must be readable synchronously from the thread-open
 * path, and several instances (toggle, ViewModel, screen) share
 * the one file. Writes use apply() and are capped, so logging
 * cannot itself jank the open being measured; every entry
 * point swallows failures — diagnostics must never break the
 * thread.
 */
class ThreadOpenDiagnostics(context: Context) {

    companion object {
        const val PREFS_NAME: String = "thread-diagnostics"
        const val KEY_ENABLED: String = "enabled"
        const val KEY_RING: String = "ring"

        /** Bounded hard, like the desktop scroll ring. */
        const val MAX_LINES: Int = 300
        const val MAX_LINE_CHARS: Int = 240
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _enabledFlow = MutableStateFlow(enabled)

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_ENABLED) {
            _enabledFlow.value = enabled
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    /** Whether diagnostics are on. Read live on every call. */
    val enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)

    /** The flag as a flow, for the Settings toggle. */
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    fun setEnabled(value: Boolean) {
        // Log the edges like desktop: "disabled" goes out before
        // the flag flips so the ring shows why lines stop;
        // "enabled" after, so it lands.
        if (!value) append("thread diagnostics disabled")
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        _enabledFlow.value = value
        if (value) append("thread diagnostics enabled")
    }

    /** Append one line (no-op while off). Never throws. */
    fun append(message: String) {
        if (!enabled) return
        runCatching {
            synchronized(RING_LOCK) {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(Date())
                val line = "$stamp ${message.take(MAX_LINE_CHARS)}"
                val lines = readLinesLocked() + line
                prefs.edit()
                    .putString(KEY_RING, lines.takeLast(MAX_LINES).joinToString("\n"))
                    .apply()
            }
        }
    }

    /** The ring as log text ("" when nothing captured yet). */
    fun read(): String = runCatching {
        synchronized(RING_LOCK) { readLinesLocked().joinToString("\n") }
    }.getOrDefault("")

    /** Empty the ring (Error log → Clear all). */
    fun clear() {
        runCatching {
            synchronized(RING_LOCK) {
                prefs.edit().remove(KEY_RING).apply()
            }
        }
    }

    private fun readLinesLocked(): List<String> =
        prefs.getString(KEY_RING, null)
            ?.split('\n')
            ?.filter { it.isNotEmpty() }
            .orEmpty()
}

/** One lock for every instance: they all share the one ring. */
private val RING_LOCK = Any()

/**
 * One thread-open trace: marks are elapsed milliseconds from
 * the ViewModel's creation, so the lines read as a timeline
 * of a single open. [begin] returns null while diagnostics
 * are off — callers hold a nullable and every mark is a
 * safe-call, so the off path costs one prefs read per open.
 */
class ThreadOpenTrace private constructor(
    private val diagnostics: ThreadOpenDiagnostics,
    private val conversationId: Long,
    private val startedAtElapsedMs: Long,
) {
    private var windowEmissions = 0
    private var conversationMarked = false
    private var firstFrameMarked = false

    /** Elapsed ms since the trace began. */
    fun elapsedMs(): Long = SystemClock.elapsedRealtime() - startedAtElapsedMs

    fun mark(event: String, details: String = "") {
        val suffix = if (details.isEmpty()) "" else " $details"
        diagnostics.append(
            "thread-open conv=$conversationId +${elapsedMs()}ms $event$suffix",
        )
    }

    /** First conversation-row emission only (it re-emits per message). */
    fun markConversationRow() {
        if (conversationMarked) return
        conversationMarked = true
        mark("conversation-row")
    }

    /**
     * Each message-window emission inside the first
     * [WINDOW_LOG_MS] of the open, capped — a burst here is
     * the window churning under the open animation.
     */
    fun markWindow(details: String) {
        windowEmissions += 1
        if (elapsedMs() <= WINDOW_LOG_MS && windowEmissions <= MAX_WINDOW_MARKS) {
            mark("window#$windowEmissions", details)
        }
    }

    /** First frame drawn after the window landed, once. */
    fun markFirstFrame(details: String) {
        if (firstFrameMarked) return
        firstFrameMarked = true
        mark("first-frame", details)
    }

    companion object {
        /** Window emissions are only interesting during the open. */
        const val WINDOW_LOG_MS: Long = 5_000L
        const val MAX_WINDOW_MARKS: Int = 12

        @Volatile
        private var currentTrace: ThreadOpenTrace? = null

        /**
         * Start a trace for [conversationId], or null while
         * diagnostics are off (or the context cannot serve
         * prefs — JVM tests with a mocked context).
         */
        fun begin(context: Context, conversationId: Long): ThreadOpenTrace? {
            val diagnostics = runCatching { ThreadOpenDiagnostics(context) }
                .getOrNull()?.takeIf { it.enabled } ?: return null
            val trace = ThreadOpenTrace(
                diagnostics = diagnostics,
                conversationId = conversationId,
                startedAtElapsedMs = SystemClock.elapsedRealtime(),
            )
            currentTrace = trace
            trace.mark("begin")
            return trace
        }

        /** The live trace for the screen's frame marks, if any. */
        fun current(conversationId: Long): ThreadOpenTrace? =
            currentTrace?.takeIf { it.conversationId == conversationId }
    }
}

/**
 * Frame-gap accumulator for the first seconds of a thread
 * open: fed frame timestamps (nanos, as `withFrameNanos`
 * delivers), it summarises how many frames blew the budget —
 * the numbers that separate "window query was slow" from
 * "media decode/layout janked the slide-in". Pure, so the
 * thresholds are unit-tested without a device.
 */
class FrameGapStats {
    private var lastFrameNanos: Long = 0L
    private var frames = 0
    private var maxGapMs = 0L
    private var over32 = 0
    private var over50 = 0
    private var over100 = 0

    fun onFrame(frameTimeNanos: Long) {
        if (lastFrameNanos != 0L) {
            val gapMs = (frameTimeNanos - lastFrameNanos) / NANOS_PER_MS
            frames += 1
            if (gapMs > maxGapMs) maxGapMs = gapMs
            if (gapMs > GAP_WARN_MS) over32 += 1
            if (gapMs > GAP_BAD_MS) over50 += 1
            if (gapMs > GAP_SEVERE_MS) over100 += 1
        }
        lastFrameNanos = frameTimeNanos
    }

    /** One log-ready line of counts only. */
    fun summary(windowMs: Long): String =
        "window=${windowMs}ms frames=$frames maxGap=${maxGapMs}ms " +
            "over32=$over32 over50=$over50 over100=$over100"

    private companion object {
        const val NANOS_PER_MS: Long = 1_000_000L
        const val GAP_WARN_MS: Long = 32L
        const val GAP_BAD_MS: Long = 50L
        const val GAP_SEVERE_MS: Long = 100L
    }
}
