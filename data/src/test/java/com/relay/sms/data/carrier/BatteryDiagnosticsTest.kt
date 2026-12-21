/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.carrier

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Battery Diagnostics measurement: discharging accumulation,
 * charging exclusion, reboot exclusion, persistence, and the
 * Relay-only activity proxies.
 */
class BatteryDiagnosticsTest {

    @TempDir
    lateinit var dir: File

    private var now = 1_000_000L
    private var elapsed = 500_000L
    private var cpu = 10_000L
    private var rx = 1_000L
    private var tx = 2_000L
    private var reading = BatteryReading(
        percent = 80,
        chargeCounterUah = 3_200_000L,
        energyCounterNwh = 12_000_000_000L,
        charging = false,
    )

    private fun diagnostics() = BatteryDiagnostics(
        file = File(dir, "battery.tsv"),
        readBattery = { reading },
        nowMs = { now },
        elapsedRealtimeMs = { elapsed },
        cpuMs = { cpu },
        networkBytes = { rx to tx },
    )

    private fun advance(ms: Long) {
        now += ms
        elapsed += ms
    }

    @Test
    fun `discharging stretch accumulates percent charge energy and rates`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        advance(3_600_000L) // one hour
        cpu += 60_000L
        rx += 5_000_000L
        tx += 1_000_000L
        reading = reading.copy(
            percent = 76,
            chargeCounterUah = 3_000_000L,
            energyCounterNwh = 11_230_000_000L,
        )

        val snapshot = diagnostics.snapshot()
        assertThat(snapshot.measuredMs).isEqualTo(3_600_000L)
        assertThat(snapshot.percentUsed).isEqualTo(4L)
        assertThat(snapshot.percentPerHour).isWithin(0.001).of(4.0)
        assertThat(snapshot.chargeUsedMah).isWithin(0.001).of(200.0)
        assertThat(snapshot.averageMa).isWithin(0.001).of(200.0)
        assertThat(snapshot.energyUsedMwh).isWithin(0.001).of(770.0)
        assertThat(snapshot.averageMw).isWithin(0.001).of(770.0)
        assertThat(snapshot.relay.cpuMs).isEqualTo(60_000L)
        assertThat(snapshot.relay.networkRxBytes).isEqualTo(5_000_000L)
        assertThat(snapshot.relay.networkTxBytes).isEqualTo(1_000_000L)
    }

    @Test
    fun `charging interval is excluded and measurement resumes after`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        advance(1_800_000L) // 30 min discharging
        reading = reading.copy(percent = 78, chargeCounterUah = 3_100_000L)
        diagnostics.snapshot()

        // Plug in; an hour of charging must not count.
        reading = reading.copy(charging = true)
        diagnostics.snapshot()
        advance(3_600_000L)
        reading = reading.copy(
            percent = 95,
            chargeCounterUah = 3_800_000L,
            charging = false,
        )
        val afterCharge = diagnostics.snapshot()
        assertThat(afterCharge.measuredMs).isEqualTo(1_800_000L)
        assertThat(afterCharge.percentUsed).isEqualTo(2L)
        assertThat(afterCharge.excludedMs).isAtLeast(3_600_000L)
        assertThat(afterCharge.chargingIntervals).isEqualTo(1L)

        advance(1_800_000L)
        reading = reading.copy(percent = 93, chargeCounterUah = 3_700_000L)
        val resumed = diagnostics.snapshot()
        assertThat(resumed.measuredMs).isEqualTo(3_600_000L)
        assertThat(resumed.percentUsed).isEqualTo(4L)
        assertThat(resumed.chargeUsedMah).isWithin(0.001).of(200.0)
    }

    @Test
    fun `charge rise between samples excludes the unseen interval`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        advance(7_200_000L) // away two hours, charged meanwhile
        reading = reading.copy(percent = 90, chargeCounterUah = 3_600_000L)

        val snapshot = diagnostics.snapshot()
        assertThat(snapshot.measuredMs).isEqualTo(0L)
        assertThat(snapshot.percentUsed).isEqualTo(0L)
        assertThat(snapshot.excludedMs).isEqualTo(7_200_000L)
        assertThat(snapshot.chargingIntervals).isEqualTo(1L)
    }

    @Test
    fun `reboot excludes the unknown stretch`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        advance(1_800_000L)
        reading = reading.copy(percent = 78, chargeCounterUah = 3_100_000L)
        diagnostics.snapshot()

        now += 3_600_000L
        elapsed = 60_000L // elapsed realtime restarted
        rx = 500L // traffic counters reset at boot
        tx = 700L
        cpu = 5_000L
        val snapshot = diagnostics.snapshot()
        assertThat(snapshot.measuredMs).isEqualTo(1_800_000L)
        assertThat(snapshot.rebootIntervals).isEqualTo(1L)
        assertThat(snapshot.excludedMs).isEqualTo(3_600_000L)
        assertThat(snapshot.relay.networkRxBytes).isEqualTo(500L)
    }

    @Test
    fun `unsupported counters read as null not zero`() {
        reading = BatteryReading(percent = 80, null, null, charging = false)
        val diagnostics = BatteryDiagnostics(
            file = File(dir, "battery.tsv"),
            readBattery = { reading },
            nowMs = { now },
            elapsedRealtimeMs = { elapsed },
            cpuMs = { cpu },
            networkBytes = { null },
        )
        diagnostics.reset()
        advance(3_600_000L)
        reading = reading.copy(percent = 77)

        val snapshot = diagnostics.snapshot()
        assertThat(snapshot.percentUsed).isEqualTo(3L)
        assertThat(snapshot.chargeUsedMah).isNull()
        assertThat(snapshot.energyUsedMwh).isNull()
        assertThat(snapshot.averageMa).isNull()
        assertThat(snapshot.relay.networkRxBytes).isNull()
    }

    @Test
    fun `measurement persists across instances and process starts count`() {
        val first = diagnostics()
        first.reset()
        advance(1_800_000L)
        reading = reading.copy(percent = 78, chargeCounterUah = 3_100_000L)
        first.snapshot()

        val second = diagnostics()
        second.onProcessStart()
        val snapshot = second.snapshot()
        assertThat(snapshot.measuredMs).isEqualTo(1_800_000L)
        assertThat(snapshot.percentUsed).isEqualTo(2L)
        assertThat(snapshot.relay.processStarts).isEqualTo(1L)
    }

    @Test
    fun `foreground service and wake lock proxies accumulate`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        diagnostics.onForeground()
        diagnostics.onSyncServiceStarted()
        diagnostics.onWakeLockAcquired()
        advance(600_000L)
        diagnostics.onWakeLockReleased()
        diagnostics.onSyncServiceStopped()
        diagnostics.onBackground()

        val relay = diagnostics.snapshot().relay
        assertThat(relay.foregroundMs).isEqualTo(600_000L)
        assertThat(relay.syncServiceMs).isEqualTo(600_000L)
        assertThat(relay.wakeLockHeldMs).isEqualTo(600_000L)
        assertThat(relay.wakeLockAcquires).isEqualTo(1L)
    }

    @Test
    fun `reset zeroes everything and rebaselines`() {
        val diagnostics = diagnostics()
        diagnostics.reset()
        advance(3_600_000L)
        reading = reading.copy(percent = 70, chargeCounterUah = 2_800_000L)
        diagnostics.snapshot()

        diagnostics.reset()
        val snapshot = diagnostics.snapshot()
        assertThat(snapshot.measuredMs).isEqualTo(0L)
        assertThat(snapshot.percentUsed).isEqualTo(0L)
        assertThat(snapshot.chargeUsedMah).isWithin(0.001).of(0.0)
        assertThat(snapshot.measuringSinceMs).isEqualTo(now)
    }
}
