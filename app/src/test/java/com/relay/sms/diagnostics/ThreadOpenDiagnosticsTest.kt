/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.diagnostics

import android.content.Context
import android.content.SharedPreferences
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Thread-open diagnostics: default OFF (nothing recorded until
 * Kristin opts in, like desktop), the ring is bounded, and the
 * frame-gap thresholds count what they claim. Plain JVM with a
 * map-backed prefs mock.
 */
class ThreadOpenDiagnosticsTest {

    private val store = mutableMapOf<String, Any?>()
    private lateinit var diagnostics: ThreadOpenDiagnostics

    @BeforeEach
    fun setUp() {
        store.clear()
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putBoolean(any(), any()) } answers {
            store[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.putString(any(), any()) } answers {
            store[firstArg()] = secondArg<String?>()
            editor
        }
        every { editor.remove(any()) } answers {
            store.remove(firstArg())
            editor
        }
        every { editor.apply() } just Runs
        val prefs = mockk<SharedPreferences> {
            every { getBoolean(any(), any()) } answers {
                store[firstArg()] as? Boolean ?: secondArg()
            }
            every { getString(any(), any()) } answers {
                store[firstArg()] as? String ?: secondArg()
            }
            every { edit() } returns editor
            every { registerOnSharedPreferenceChangeListener(any()) } just Runs
        }
        val context = mockk<Context> {
            every {
                getSharedPreferences(ThreadOpenDiagnostics.PREFS_NAME, Context.MODE_PRIVATE)
            } returns prefs
        }
        diagnostics = ThreadOpenDiagnostics(context)
    }

    @Test
    fun `default off records nothing`() {
        assertThat(diagnostics.enabled).isFalse()
        diagnostics.append("thread-open conv=1 +0ms begin")
        assertThat(diagnostics.read()).isEmpty()
    }

    @Test
    fun `enabling logs the edge and appends, disabling stops`() {
        diagnostics.setEnabled(true)
        diagnostics.append("thread-open conv=1 +10ms window#1 msgs=40")
        diagnostics.setEnabled(false)
        diagnostics.append("thread-open conv=1 +20ms window#2 msgs=40")
        val lines = diagnostics.read().lines()
        assertThat(lines).hasSize(3)
        assertThat(lines[0]).contains("thread diagnostics enabled")
        assertThat(lines[1]).contains("window#1")
        assertThat(lines[2]).contains("thread diagnostics disabled")
    }

    @Test
    fun `ring is capped at the last lines`() {
        diagnostics.setEnabled(true)
        repeat(ThreadOpenDiagnostics.MAX_LINES + 25) { i ->
            diagnostics.append("line $i")
        }
        val lines = diagnostics.read().lines()
        assertThat(lines).hasSize(ThreadOpenDiagnostics.MAX_LINES)
        assertThat(lines.last()).contains("line ${ThreadOpenDiagnostics.MAX_LINES + 24}")
    }

    @Test
    fun `clear empties the ring`() {
        diagnostics.setEnabled(true)
        diagnostics.append("line")
        diagnostics.clear()
        assertThat(diagnostics.read()).isEmpty()
    }

    @Test
    fun `frame gaps count over each threshold`() {
        val stats = FrameGapStats()
        var t = 1_000_000_000L
        stats.onFrame(t)
        // 16ms, 40ms, 60ms, 120ms gaps.
        for (gapMs in listOf(16L, 40L, 60L, 120L)) {
            t += gapMs * 1_000_000L
            stats.onFrame(t)
        }
        assertThat(stats.summary(5_000L)).isEqualTo(
            "window=5000ms frames=4 maxGap=120ms over32=3 over50=2 over100=1",
        )
    }
}
