/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import android.content.Context
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.relay.sms.data.carrier.BatteryDiagnostics
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bounded partial wakelock for live direct connections
 * (Kristin, 2026-12-30): screen timeout or the power
 * button cut connections the heartbeat otherwise held,
 * because nothing kept the CPU running with the screen
 * off — the keepalive loop and WebRTC consent checks
 * froze, the peer saw silence, ICE failed.
 *
 * Held only while a connected peer is inside its
 * five-minute idle window, refreshed by real activity
 * only (never heartbeat/ping traffic), released on
 * connection close, and hard-capped per acquire by
 * [DirectWakeLockPolicy] so it can never keep the CPU
 * awake indefinitely. Worst case is the idle window
 * plus grace after the last real activity per
 * connection — the same bound the connection itself
 * already has. Screen-on cost is nil in practice (the
 * CPU is awake anyway); screen-off cost is the CPU
 * staying up for at most that window while a
 * conversation is warm, against 2 setup SMS per side
 * for every reconnect it prevents.
 *
 * Deliberately no Wi-Fi lock in this slice: that needs
 * the broader `CHANGE_WIFI_STATE` permission, and the
 * 10s heartbeat/ping traffic already wakes the radio
 * on the outbound side. If device testing still shows
 * screen-off drops with the CPU held, a Wi-Fi lock is
 * the next lever, with the permission tradeoff named.
 *
 * Swipe-killing the app still ends the connection:
 * the process is gone, and no wakelock survives that.
 * (When a foreground service is already running —
 * linked-device sync, or the opt-in keep-alive mode —
 * the process and connection can survive the swipe;
 * that is existing behavior, not something this lock
 * adds.) After a kill, return reconnects through the
 * existing bounded paths: thread open, or answering
 * the peer's next offer, both under the attempt
 * spacing/backoff/budget rules.
 *
 * Never throws: a wakelock failure degrades to "no
 * lock" and the connection behaves as before.
 * `WAKE_LOCK` is a normal install-time permission
 * already declared for sync streaming.
 */
@Singleton
class DirectWakeLock @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val appContext: Context = context

    private val wakeLock: PowerManager.WakeLock? = runCatching {
        context.getSystemService<PowerManager>()
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
            ?.apply { setReferenceCounted(false) }
    }.getOrNull().also {
        if (it == null) {
            Timber.w("DirectWakeLock: no wakelock available, direct runs unlocked")
        }
    }

    private val stateLock = Any()
    private val state = DirectWakeLockState()
    private var held: Boolean = false

    /** Real activity for a connected peer; see policy. */
    fun onRealActivity(canonical: String) {
        val lock = wakeLock ?: return
        synchronized(stateLock) {
            val timeout = state.onRealActivity(
                canonical,
                System.currentTimeMillis(),
            ) ?: return
            // Release-then-acquire: re-acquiring a held
            // non-reference-counted lock does not reliably
            // extend its timeout, and the gap is inside
            // this synchronized block with the CPU awake.
            val wasHeld = held
            if (held) {
                runCatching { lock.release() }
                held = false
            }
            runCatching { lock.acquire(timeout) }
                .onSuccess {
                    held = true
                    // Count holds, not refreshes: the
                    // diagnostics counter pairs acquires
                    // with releases for held duration.
                    if (!wasHeld) {
                        runCatching {
                            BatteryDiagnostics.get(appContext)
                                .onWakeLockAcquired()
                        }
                    }
                }
                .onFailure { t ->
                    Timber.w(t, "DirectWakeLock: acquire failed")
                }
        }
    }

    /** The peer's connection closed for any reason. */
    fun onPeerClosed(canonical: String) {
        synchronized(stateLock) {
            if (state.onPeerClosed(canonical)) releaseLocked()
        }
    }

    /**
     * Periodic expiry sweep from the keepalive loop, so
     * a missed close cannot hold the lock past its
     * deadline while the process lives. The acquire
     * timeout is the backstop when nothing runs.
     */
    fun sweep() {
        synchronized(stateLock) {
            if (state.sweep(System.currentTimeMillis())) {
                releaseLocked()
            }
        }
    }

    private fun releaseLocked() {
        val lock = wakeLock ?: return
        if (!held) return
        held = false
        runCatching { lock.release() }
            .onFailure { t ->
                // Release throws only when not held (the
                // timeout already dropped it): that is
                // the state we wanted anyway.
                Timber.w(t, "DirectWakeLock: release failed")
            }
        runCatching {
            BatteryDiagnostics.get(appContext).onWakeLockReleased()
        }
    }

    private companion object {
        const val TAG = "Relay:Direct"
    }
}
