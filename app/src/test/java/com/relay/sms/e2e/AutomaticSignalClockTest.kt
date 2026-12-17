/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AutomaticSignalClockTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `entries survive a restart with count and stamp`() {
        val file = File(Files.createTempDirectory("asc").toFile(), "clock.txt")
        AutomaticSignalClock(file).put(
            "profile-req:+15550001",
            AutomaticSignalClock.Entry(now, count = 2, stamp = 42L),
        )
        // A fresh instance (process restart / unlock) still
        // holds the clock, so the sender does not re-send.
        val entry = AutomaticSignalClock(file).get("profile-req:+15550001")
        assertThat(entry).isEqualTo(
            AutomaticSignalClock.Entry(now, count = 2, stamp = 42L),
        )
    }

    @Test
    fun `tryAcquire caps one answer per interval across restarts`() {
        val file = File(Files.createTempDirectory("asc").toFile(), "clock.txt")
        val hour = 3_600_000L
        assertThat(
            AutomaticSignalClock(file).tryAcquire("boot-answer:+15550001", now, hour),
        ).isTrue()
        assertThat(
            AutomaticSignalClock(file)
                .tryAcquire("boot-answer:+15550001", now + hour - 1, hour),
        ).isFalse()
        // A different requester is a different clock.
        assertThat(
            AutomaticSignalClock(file).tryAcquire("boot-answer:+15550002", now, hour),
        ).isTrue()
        // After the interval the same requester may be answered again.
        assertThat(
            AutomaticSignalClock(file)
                .tryAcquire("boot-answer:+15550001", now + hour, hour),
        ).isTrue()
    }

    @Test
    fun `remove clears the entry and corrupt lines are dropped`() {
        val dir = Files.createTempDirectory("asc").toFile()
        val file = File(dir, "clock.txt")
        file.writeText("garbage line\nchunk-req:a:b|notanumber|1|2\n")
        val clock = AutomaticSignalClock(file)
        assertThat(clock.get("chunk-req:a:b")).isNull()
        clock.put("chunk-req:a:b", AutomaticSignalClock.Entry(now, 1, 3L))
        assertThat(AutomaticSignalClock(file).get("chunk-req:a:b")).isNotNull()
        clock.remove("chunk-req:a:b")
        assertThat(AutomaticSignalClock(file).get("chunk-req:a:b")).isNull()
    }

    @Test
    fun `profile announce stamp survives retention pruning`() {
        val file = File(Files.createTempDirectory("asc").toFile(), "clock.txt")
        val clock = AutomaticSignalClock(file)
        // Announced a week ago; an unrelated clock write now
        // prunes old clock entries but must keep the announce
        // stamp — forgetting it re-announced an unchanged
        // profile on the next thread entry (2026-12-17).
        clock.put(
            "profile-announce:+15550001",
            AutomaticSignalClock.Entry(now, stamp = 456L),
        )
        // The profile-request record is state too (its
        // complete-profile interval is itself a week —
        // pruning at a week forgot it just as it came due);
        // an ordinary clock still prunes.
        clock.put("profile-req:+15550001", AutomaticSignalClock.Entry(now))
        clock.put("chunk-req:+15550001:tid", AutomaticSignalClock.Entry(now))
        val later = now + AutomaticSignalClock.RETENTION_MS + 1
        clock.put("boot-answer:+15550001", AutomaticSignalClock.Entry(later))
        // Across a restart too: the stamp is state, not a clock.
        val reopened = AutomaticSignalClock(file)
        assertThat(reopened.get("profile-announce:+15550001")?.stamp)
            .isEqualTo(456L)
        assertThat(reopened.get("profile-req:+15550001")).isNotNull()
        assertThat(reopened.get("chunk-req:+15550001:tid")).isNull()
        assertThat(reopened.get("boot-answer:+15550001")).isNotNull()
    }

    @Test
    fun `tryClaim bounds count and spacing across restarts`() {
        val file = File(Files.createTempDirectory("asc").toFile(), "clock.txt")
        val interval = 600_000L
        assertThat(
            AutomaticSignalClock(file)
                .tryClaim("chunk-resend:+15550001:tid", now, interval, maxCount = 2),
        ).isTrue()
        // Inside the spacing: refused, budget not burned.
        assertThat(
            AutomaticSignalClock(file)
                .tryClaim("chunk-resend:+15550001:tid", now + 1, interval, maxCount = 2),
        ).isFalse()
        assertThat(
            AutomaticSignalClock(file).tryClaim(
                "chunk-resend:+15550001:tid",
                now + interval,
                interval,
                maxCount = 2,
            ),
        ).isTrue()
        // Budget spent: refused however long the wait.
        assertThat(
            AutomaticSignalClock(file).tryClaim(
                "chunk-resend:+15550001:tid",
                now + interval * 10,
                interval,
                maxCount = 2,
            ),
        ).isFalse()
    }

    @Test
    fun `state entries survive retention pruning`() {
        val file = File(Files.createTempDirectory("asc").toFile(), "clock.txt")
        val clock = AutomaticSignalClock(file)
        clock.put("profile-acked:+15550001", AutomaticSignalClock.Entry(now, stamp = 7L))
        clock.put("profile-req:+15550001", AutomaticSignalClock.Entry(now, stamp = 9L))
        clock.put("profile-ack:+15550001:9:none", AutomaticSignalClock.Entry(now))
        val later = now + AutomaticSignalClock.RETENTION_MS + 1
        clock.put("boot-answer:+15550001", AutomaticSignalClock.Entry(later))
        val reopened = AutomaticSignalClock(file)
        assertThat(reopened.get("profile-acked:+15550001")?.stamp).isEqualTo(7L)
        assertThat(reopened.get("profile-req:+15550001")?.stamp).isEqualTo(9L)
        // Ordinary clocks still prune.
        assertThat(reopened.get("profile-ack:+15550001:9:none")).isNull()
    }

    @Test
    fun `null file keeps the same logic in memory`() {
        val clock = AutomaticSignalClock(null as java.io.File?)
        assertThat(clock.tryAcquire("k", now, 60_000L)).isTrue()
        assertThat(clock.tryAcquire("k", now + 1_000L, 60_000L)).isFalse()
        assertThat(clock.get("k")?.atMs).isEqualTo(now)
    }
}
