/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.carrier

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File

/** One raw battery reading; null fields are values this device does not report. */
data class BatteryReading(
    val percent: Int?,
    /** Remaining charge in microamp-hours ([BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER]). */
    val chargeCounterUah: Long?,
    /** Remaining energy in nanowatt-hours ([BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER]). */
    val energyCounterNwh: Long?,
    /** Plugged in or charging: drain measurement pauses. */
    val charging: Boolean,
)

/** Relay-only activity counters sampled alongside the device battery. */
data class RelayActivitySnapshot(
    val cpuMs: Long,
    val foregroundMs: Long,
    val syncServiceMs: Long,
    val wakeLockHeldMs: Long,
    val wakeLockAcquires: Long,
    /** Null when the device does not report per-UID traffic. */
    val networkRxBytes: Long?,
    val networkTxBytes: Long?,
    val processStarts: Long,
)

/**
 * Battery measurement since the last Diagnostics reset.
 *
 * The battery numbers are DEVICE-WIDE: Android does not expose
 * exact per-app milliamp-hours to ordinary apps (the battery
 * stats APIs need a signature permission), so screen, radio and
 * every other app are inside [percentUsed] / [chargeUsedMah].
 * [relay] carries the Relay-only activity proxies (CPU time,
 * foreground time, sync-service time, wake-lock holds, UID
 * network bytes) that separate Relay's own activity from the
 * device total when comparing builds — e.g. before/after a
 * possible WebRTC keepalive change.
 */
data class BatterySnapshot(
    val measuringSinceMs: Long,
    val currentPercent: Int?,
    val chargingNow: Boolean,
    /** Discharging time actually measured (charging intervals excluded). */
    val measuredMs: Long,
    /** Time excluded because charging was detected in it. */
    val excludedMs: Long,
    val chargingIntervals: Long,
    val rebootIntervals: Long,
    val percentUsed: Long,
    /** Null when the device reports no charge counter. */
    val chargeUsedMah: Double?,
    /** Null when the device reports no energy counter. */
    val energyUsedMwh: Double?,
    val relay: RelayActivitySnapshot,
) {
    val percentPerHour: Double?
        get() = if (measuredMs > 0L) percentUsed * 3_600_000.0 / measuredMs else null

    /** Average device-wide current draw over the measured time. */
    val averageMa: Double?
        get() = chargeUsedMah?.let {
            if (measuredMs > 0L) it * 3_600_000.0 / measuredMs else null
        }

    /** Average device-wide power draw over the measured time. */
    val averageMw: Double?
        get() = energyUsedMwh?.let {
            if (measuredMs > 0L) it * 3_600_000.0 / measuredMs else null
        }
}

/**
 * Local-only battery/activity measurement for Diagnostics
 * (Kristin, 2026-12-21: compare drain before/after possible
 * WebRTC keepalives, and separate Relay's activity from other
 * apps polluting the device total).
 *
 * How it works: a baseline is taken at Diagnostics reset (and
 * on first install), then every sample — app start, foreground
 * transitions, wake-lock/service edges, and the Diagnostics
 * screen's once-a-second refresh — reconciles the hardware
 * counters against the last sample. Discharging stretches
 * accumulate measured time and counter drops. An interval in
 * which charging is detected (plugged in at sample time, or
 * the charge counter / percentage rose since the last sample)
 * is excluded whole and counted in
 * [BatterySnapshot.excludedMs]: conservative, because a charge
 * that started and finished entirely between two samples with
 * the counter ending below the last sample cannot be seen —
 * opening Diagnostics before plugging in and after unplugging
 * keeps the excluded stretch small and honest. A reboot
 * (elapsed-realtime going backwards) likewise excludes the
 * unknown stretch. Everything persists in one small file, so
 * process death loses at most the stretch since the last
 * sample. Nothing leaves the device; no new permission —
 * battery level/counters and own-UID traffic are readable by
 * any app.
 */
class BatteryDiagnostics internal constructor(
    private val file: File?,
    private val readBattery: () -> BatteryReading,
    private val nowMs: () -> Long,
    private val elapsedRealtimeMs: () -> Long,
    private val cpuMs: () -> Long,
    private val networkBytes: () -> Pair<Long, Long>?,
) {
    private var baselineMs = 0L
    private var measuredMs = 0L
    private var excludedMs = 0L
    private var chargingIntervals = 0L
    private var rebootIntervals = 0L
    private var percentUsed = 0L
    private var chargeUsedUah = 0L
    private var energyUsedNwh = 0L
    private var chargeSupported = false
    private var energySupported = false

    private var segmentStartMs = 0L
    private var segmentCharging = false
    private var segmentPercent: Int? = null
    private var segmentChargeUah: Long? = null
    private var segmentEnergyNwh: Long? = null

    private var lastSampleMs = 0L
    private var lastElapsedRealtimeMs = 0L
    private var lastPercent: Int? = null
    private var lastChargeUah: Long? = null
    private var lastEnergyNwh: Long? = null

    private var cpuAccumMs = 0L
    private var lastCpuMs = 0L
    private var netRxAccum = 0L
    private var netTxAccum = 0L
    private var lastRx = -1L
    private var lastTx = -1L
    private var networkSupported = false

    private var foregroundAccumMs = 0L
    private var foregroundSinceMs = 0L
    private var currentlyForeground = false
    private var serviceAccumMs = 0L
    private var serviceSinceMs = 0L
    private var serviceCount = 0
    private var wakeLockAccumMs = 0L
    private var wakeLockSinceMs = 0L
    private var wakeLockAcquires = 0L
    private var processStarts = 0L

    init {
        load()
    }

    /** Current measurement, reconciling one fresh sample first. */
    @Synchronized
    fun snapshot(): BatterySnapshot {
        val reading = sample()
        val now = nowMs()
        var liveMeasured = measuredMs
        var livePercent = percentUsed
        var liveChargeUah = chargeUsedUah
        var liveEnergyNwh = energyUsedNwh
        if (!segmentCharging && baselineMs > 0L) {
            liveMeasured += (now - segmentStartMs).coerceAtLeast(0L)
            livePercent += drop(segmentPercent, reading.percent)
            liveChargeUah += drop(segmentChargeUah, reading.chargeCounterUah)
            liveEnergyNwh += drop(segmentEnergyNwh, reading.energyCounterNwh)
        }
        return BatterySnapshot(
            measuringSinceMs = baselineMs,
            currentPercent = reading.percent,
            chargingNow = reading.charging,
            measuredMs = liveMeasured,
            excludedMs = excludedMs,
            chargingIntervals = chargingIntervals,
            rebootIntervals = rebootIntervals,
            percentUsed = livePercent,
            chargeUsedMah = if (chargeSupported) liveChargeUah / 1_000.0 else null,
            energyUsedMwh = if (energySupported) liveEnergyNwh / 1_000_000.0 else null,
            relay = RelayActivitySnapshot(
                cpuMs = cpuAccumMs,
                foregroundMs = foregroundAccumMs + since(foregroundSinceMs, now),
                syncServiceMs = serviceAccumMs + since(serviceSinceMs, now),
                wakeLockHeldMs = wakeLockAccumMs + since(wakeLockSinceMs, now),
                wakeLockAcquires = wakeLockAcquires,
                networkRxBytes = if (networkSupported) netRxAccum else null,
                networkTxBytes = if (networkSupported) netTxAccum else null,
                processStarts = processStarts,
            ),
        )
    }

    /** Zeroes the measurement and re-baselines at the current reading. */
    @Synchronized
    fun reset() {
        val now = nowMs()
        val reading = readBattery()
        baselineMs = now
        measuredMs = 0L
        excludedMs = 0L
        chargingIntervals = 0L
        rebootIntervals = 0L
        percentUsed = 0L
        chargeUsedUah = 0L
        energyUsedNwh = 0L
        cpuAccumMs = 0L
        lastCpuMs = cpuMs()
        netRxAccum = 0L
        netTxAccum = 0L
        val net = networkBytes()
        networkSupported = net != null
        lastRx = net?.first ?: -1L
        lastTx = net?.second ?: -1L
        foregroundAccumMs = 0L
        foregroundSinceMs = if (currentlyForeground) now else 0L
        serviceAccumMs = 0L
        serviceSinceMs = if (serviceCount > 0) now else 0L
        wakeLockAccumMs = 0L
        wakeLockSinceMs = if (wakeLockSinceMs > 0L) now else 0L
        wakeLockAcquires = 0L
        processStarts = 0L
        startSegment(now, reading)
        remember(now, reading)
        persist()
    }

    /** App-process start: closes stale open stretches at the last sample. */
    @Synchronized
    fun onProcessStart() {
        val now = nowMs()
        if (baselineMs == 0L) {
            reset()
            return
        }
        processStarts++
        // Stretches left open by a dead process end at the last
        // sample we actually saw, never at "now".
        if (foregroundSinceMs > 0L) {
            foregroundAccumMs += (lastSampleMs - foregroundSinceMs).coerceAtLeast(0L)
            foregroundSinceMs = 0L
        }
        if (serviceSinceMs > 0L) {
            serviceAccumMs += (lastSampleMs - serviceSinceMs).coerceAtLeast(0L)
            serviceSinceMs = 0L
            serviceCount = 0
        }
        if (wakeLockSinceMs > 0L) {
            wakeLockAccumMs += (lastSampleMs - wakeLockSinceMs).coerceAtLeast(0L)
            wakeLockSinceMs = 0L
        }
        currentlyForeground = false
        sample()
        persist()
    }

    @Synchronized
    fun onForeground() {
        sample()
        currentlyForeground = true
        if (foregroundSinceMs == 0L) foregroundSinceMs = nowMs()
        persist()
    }

    @Synchronized
    fun onBackground() {
        sample()
        currentlyForeground = false
        if (foregroundSinceMs > 0L) {
            foregroundAccumMs += (nowMs() - foregroundSinceMs).coerceAtLeast(0L)
            foregroundSinceMs = 0L
        }
        persist()
    }

    /** Sync wake lock taken (first holder). */
    @Synchronized
    fun onWakeLockAcquired() {
        if (baselineMs == 0L) reset()
        wakeLockAcquires++
        if (wakeLockSinceMs == 0L) wakeLockSinceMs = nowMs()
        persist()
    }

    /** Sync wake lock released (last holder). */
    @Synchronized
    fun onWakeLockReleased() {
        if (wakeLockSinceMs > 0L) {
            wakeLockAccumMs += (nowMs() - wakeLockSinceMs).coerceAtLeast(0L)
            wakeLockSinceMs = 0L
        }
        persist()
    }

    /** A sync foreground service started (hub or client). */
    @Synchronized
    fun onSyncServiceStarted() {
        if (baselineMs == 0L) reset()
        serviceCount++
        if (serviceSinceMs == 0L) serviceSinceMs = nowMs()
        persist()
    }

    /** A sync foreground service stopped. */
    @Synchronized
    fun onSyncServiceStopped() {
        serviceCount = (serviceCount - 1).coerceAtLeast(0)
        if (serviceCount == 0 && serviceSinceMs > 0L) {
            serviceAccumMs += (nowMs() - serviceSinceMs).coerceAtLeast(0L)
            serviceSinceMs = 0L
        }
        persist()
    }

    private fun since(startMs: Long, now: Long): Long =
        if (startMs > 0L) (now - startMs).coerceAtLeast(0L) else 0L

    private fun drop(from: Int?, to: Int?): Long =
        if (from != null && to != null) (from - to).coerceAtLeast(0).toLong() else 0L

    private fun drop(from: Long?, to: Long?): Long =
        if (from != null && to != null) (from - to).coerceAtLeast(0L) else 0L

    private fun startSegment(now: Long, reading: BatteryReading) {
        segmentStartMs = now
        segmentCharging = reading.charging
        segmentPercent = reading.percent
        segmentChargeUah = reading.chargeCounterUah
        segmentEnergyNwh = reading.energyCounterNwh
        if (reading.chargeCounterUah != null) chargeSupported = true
        if (reading.energyCounterNwh != null) energySupported = true
    }

    private fun remember(now: Long, reading: BatteryReading) {
        lastSampleMs = now
        lastElapsedRealtimeMs = elapsedRealtimeMs()
        lastPercent = reading.percent
        lastChargeUah = reading.chargeCounterUah
        lastEnergyNwh = reading.energyCounterNwh
    }

    /** Closes the open segment at [endMs] using [end] counter values. */
    private fun closeSegment(endMs: Long, end: BatteryReading) {
        val span = (endMs - segmentStartMs).coerceAtLeast(0L)
        if (segmentCharging) {
            excludedMs += span
        } else {
            measuredMs += span
            percentUsed += drop(segmentPercent, end.percent)
            chargeUsedUah += drop(segmentChargeUah, end.chargeCounterUah)
            energyUsedNwh += drop(segmentEnergyNwh, end.energyCounterNwh)
        }
    }

    private fun lastReading(): BatteryReading = BatteryReading(
        percent = lastPercent,
        chargeCounterUah = lastChargeUah,
        energyCounterNwh = lastEnergyNwh,
        charging = segmentCharging,
    )

    /**
     * Reconciles one fresh reading: accumulates CPU/network
     * deltas and closes/reopens the battery segment when
     * charging starts or ends, or a reboot is detected.
     */
    private fun sample(): BatteryReading {
        val now = nowMs()
        val reading = readBattery()
        if (baselineMs == 0L) {
            reset()
            return reading
        }
        accumulateCpuAndNetwork()
        val rebooted = elapsedRealtimeMs() < lastElapsedRealtimeMs
        val chargeRose = chargeRose(reading)
        when {
            rebooted -> {
                closeSegment(lastSampleMs, lastReading())
                excludedMs += (now - lastSampleMs).coerceAtLeast(0L)
                rebootIntervals++
                startSegment(now, reading)
            }
            !segmentCharging && (reading.charging || chargeRose) -> {
                // Charging began somewhere since the last sample:
                // close at that sample and exclude the rest.
                closeSegment(lastSampleMs, lastReading())
                excludedMs += (now - lastSampleMs).coerceAtLeast(0L)
                chargingIntervals++
                startSegment(now, reading.copy(charging = true))
            }
            segmentCharging && !reading.charging -> {
                closeSegment(now, reading)
                startSegment(now, reading)
            }
            else -> Unit
        }
        remember(now, reading)
        persist()
        return reading
    }

    private fun accumulateCpuAndNetwork() {
        val cpu = cpuMs()
        cpuAccumMs += if (cpu >= lastCpuMs) cpu - lastCpuMs else cpu
        lastCpuMs = cpu
        val net = networkBytes()
        if (net != null) {
            networkSupported = true
            netRxAccum += delta(lastRx, net.first)
            netTxAccum += delta(lastTx, net.second)
            lastRx = net.first
            lastTx = net.second
        }
    }

    /** Counter delta; a decrease means the counter reset (reboot). */
    private fun delta(last: Long, current: Long): Long = when {
        last < 0L -> 0L
        current >= last -> current - last
        else -> current
    }

    private fun load() {
        val lines = runCatching { file?.readLines() }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('\t')
            val value = parts.getOrNull(1)?.toLongOrNull() ?: continue
            when (parts.firstOrNull()) {
                "baselineMs" -> baselineMs = value
                "measuredMs" -> measuredMs = value
                "excludedMs" -> excludedMs = value
                "chargingIntervals" -> chargingIntervals = value
                "rebootIntervals" -> rebootIntervals = value
                "percentUsed" -> percentUsed = value
                "chargeUsedUah" -> chargeUsedUah = value
                "energyUsedNwh" -> energyUsedNwh = value
                "chargeSupported" -> chargeSupported = value != 0L
                "energySupported" -> energySupported = value != 0L
                "segmentStartMs" -> segmentStartMs = value
                "segmentCharging" -> segmentCharging = value != 0L
                "segmentPercent" -> segmentPercent = value.toInt().takeIf { it >= 0 }
                "segmentChargeUah" -> segmentChargeUah = value.takeIf { it >= 0L }
                "segmentEnergyNwh" -> segmentEnergyNwh = value.takeIf { it >= 0L }
                "lastSampleMs" -> lastSampleMs = value
                "lastElapsedRealtimeMs" -> lastElapsedRealtimeMs = value
                "lastPercent" -> lastPercent = value.toInt().takeIf { it >= 0 }
                "lastChargeUah" -> lastChargeUah = value.takeIf { it >= 0L }
                "lastEnergyNwh" -> lastEnergyNwh = value.takeIf { it >= 0L }
                else -> loadActivity(parts.firstOrNull(), value)
            }
        }
    }

    /** Activity-proxy lines from the measurement file (see [load]). */
    private fun loadActivity(name: String?, value: Long) {
        when (name) {
            "cpuAccumMs" -> cpuAccumMs = value
            "lastCpuMs" -> lastCpuMs = value
            "netRxAccum" -> netRxAccum = value
            "netTxAccum" -> netTxAccum = value
            "lastRx" -> lastRx = value
            "lastTx" -> lastTx = value
            "networkSupported" -> networkSupported = value != 0L
            "foregroundAccumMs" -> foregroundAccumMs = value
            "foregroundSinceMs" -> foregroundSinceMs = value
            "serviceAccumMs" -> serviceAccumMs = value
            "serviceSinceMs" -> serviceSinceMs = value
            "wakeLockAccumMs" -> wakeLockAccumMs = value
            "wakeLockSinceMs" -> wakeLockSinceMs = value
            "wakeLockAcquires" -> wakeLockAcquires = value
            "processStarts" -> processStarts = value
        }
    }

    private fun chargeRose(reading: BatteryReading): Boolean {
        val charge = lastChargeUah
        val percent = lastPercent
        val chargeRose = charge != null && reading.chargeCounterUah != null &&
            reading.chargeCounterUah > charge
        val percentRose = percent != null && reading.percent != null &&
            reading.percent > percent
        return chargeRose || percentRose
    }

    private fun persist() {
        val target = file ?: return
        runCatching {
            val text = buildString {
                fun row(name: String, value: Long) {
                    append(name).append('\t').append(value).append('\n')
                }
                row("baselineMs", baselineMs)
                row("measuredMs", measuredMs)
                row("excludedMs", excludedMs)
                row("chargingIntervals", chargingIntervals)
                row("rebootIntervals", rebootIntervals)
                row("percentUsed", percentUsed)
                row("chargeUsedUah", chargeUsedUah)
                row("energyUsedNwh", energyUsedNwh)
                row("chargeSupported", if (chargeSupported) 1L else 0L)
                row("energySupported", if (energySupported) 1L else 0L)
                row("segmentStartMs", segmentStartMs)
                row("segmentCharging", if (segmentCharging) 1L else 0L)
                row("segmentPercent", segmentPercent?.toLong() ?: -1L)
                row("segmentChargeUah", segmentChargeUah ?: -1L)
                row("segmentEnergyNwh", segmentEnergyNwh ?: -1L)
                row("lastSampleMs", lastSampleMs)
                row("lastElapsedRealtimeMs", lastElapsedRealtimeMs)
                row("lastPercent", lastPercent?.toLong() ?: -1L)
                row("lastChargeUah", lastChargeUah ?: -1L)
                row("lastEnergyNwh", lastEnergyNwh ?: -1L)
                row("cpuAccumMs", cpuAccumMs)
                row("lastCpuMs", lastCpuMs)
                row("netRxAccum", netRxAccum)
                row("netTxAccum", netTxAccum)
                row("lastRx", lastRx)
                row("lastTx", lastTx)
                row("networkSupported", if (networkSupported) 1L else 0L)
                row("foregroundAccumMs", foregroundAccumMs)
                row("foregroundSinceMs", foregroundSinceMs)
                row("serviceAccumMs", serviceAccumMs)
                row("serviceSinceMs", serviceSinceMs)
                row("wakeLockAccumMs", wakeLockAccumMs)
                row("wakeLockSinceMs", wakeLockSinceMs)
                row("wakeLockAcquires", wakeLockAcquires)
                row("processStarts", processStarts)
            }
            val tmp = File(target.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val FILE_NAME = "battery-diagnostics.tsv"

        @Volatile
        private var instance: BatteryDiagnostics? = null

        /**
         * The process-wide measurement, created on first use.
         * [install] from the Application starts foreground
         * tracking at process start; Diagnostics reaching it
         * first still works, foreground time just starts then.
         */
        fun get(context: Context): BatteryDiagnostics =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        /** Starts process-lifetime tracking (foreground/background, starts). */
        fun install(context: Context) {
            val diagnostics = get(context)
            diagnostics.onProcessStart()
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        diagnostics.onForeground()
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        diagnostics.onBackground()
                    }
                },
            )
        }

        private fun create(context: Context): BatteryDiagnostics = BatteryDiagnostics(
            file = File(context.filesDir, FILE_NAME),
            readBattery = { readBattery(context) },
            nowMs = System::currentTimeMillis,
            elapsedRealtimeMs = SystemClock::elapsedRealtime,
            cpuMs = Process::getElapsedCpuTime,
            networkBytes = {
                val uid = Process.myUid()
                val rx = TrafficStats.getUidRxBytes(uid)
                val tx = TrafficStats.getUidTxBytes(uid)
                if (rx == TrafficStats.UNSUPPORTED.toLong() ||
                    tx == TrafficStats.UNSUPPORTED.toLong()
                ) {
                    null
                } else {
                    rx to tx
                }
            },
        )

        private fun readBattery(context: Context): BatteryReading {
            val manager = context.getSystemService(BatteryManager::class.java)
            val intent = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val percent = when {
                level >= 0 && scale > 0 -> {
                    level * 100 / scale
                }
                else -> {
                    manager
                        ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                        ?.takeIf { it in 0..100 }
                }
            }
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val charging = plugged != 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val charge = manager
                ?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
                ?.takeIf { it > 0L }
            val energy = manager
                ?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
                ?.takeIf { it > 0L }
            return BatteryReading(percent, charge, energy, charging)
        }
    }
}
