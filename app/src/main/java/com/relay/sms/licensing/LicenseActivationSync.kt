/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Drives server activation (see [LicenseActivation]): the
 * claim at the moment a key is activated, the opportunistic
 * retry of a claim owed from an offline install, the daily
 * re-check on app start / resume and on the Pro screen, and
 * the best-effort release when a key is removed.
 *
 * Hub only, checked before every request: a linked tablet /
 * client (client mode) inherits Pro from the hub phone over
 * the device link and must never claim a separate hub. A
 * standalone tablet is a hub and claims like a phone. The
 * mode is asked fresh each round, so linking or unlinking
 * takes effect without a restart.
 *
 * [configure] is called once from `Application.onCreate`
 * with the mode / linked-count providers; until then every
 * entry point is a no-op, so nothing can contact the server
 * before the mode is knowable.
 */
object LicenseActivationSync {

    private var scope: CoroutineScope? = null
    private var isHub: (suspend () -> Boolean)? = null
    private var deviceCount: (suspend () -> Int?)? = null
    private var appVersion: String = ""
    private val mutex = Mutex()

    /** Wires the providers. Called once at startup. */
    fun configure(
        scope: CoroutineScope,
        appVersion: String,
        isHub: suspend () -> Boolean,
        deviceCount: suspend () -> Int?,
    ) {
        this.scope = scope
        this.appVersion = appVersion
        this.isHub = isHub
        this.deviceCount = deviceCount
    }

    /** True when this device is the hub (false before configure). */
    suspend fun isHubDevice(): Boolean = isHub?.invoke() ?: false

    /**
     * App start / resume / Pro screen entry: contacts the
     * server only when [activationDue] says a claim is owed
     * or the daily re-check has come due ([force] on the Pro
     * screen). Fire-and-forget; offline changes nothing.
     */
    fun onForeground(force: Boolean = false) {
        val scope = scope ?: return
        scope.launch { runDue(force) }
    }

    /**
     * The user just activated (or re-activated) a key: claim
     * it now, immediately, when online. Returns the verdict
     * for the screen's message, or null when this device is
     * not the hub / no key is installed. Offline answers
     * [ActivationOutcome.Unavailable] and the claim stays
     * pending for the opportunistic retry — a signed key
     * already works locally either way.
     */
    suspend fun activateNow(): ActivationOutcome? {
        if (LicenseStore.installedKey() == null) return null
        if (!isHubDevice()) return null
        return mutex.withLock {
            val key = LicenseStore.installedKey() ?: return@withLock null
            post(key, ActivationIntent.ACTIVATE)
        }
    }

    /**
     * Removes the key locally at once, then releases the
     * server claim best-effort. The local removal never waits
     * on the network; a failed release simply leaves the
     * claim for the next phone's activation to supersede.
     */
    fun removeKey() {
        val removed = LicenseStore.removeKey() ?: return
        val scope = scope ?: return
        scope.launch {
            if (!isHubDevice()) return@launch
            mutex.withLock {
                val (key, activationId) = removed
                if (activationId != null) {
                    post(key, ActivationIntent.REMOVE, activationId, applyOutcome = false)
                }
            }
        }
    }

    private suspend fun runDue(force: Boolean) {
        activationDue(
            hasKey = LicenseStore.installedKey() != null,
            blockedReason = LicenseStore.blockedReason(),
            claimPending = LicenseStore.claimPending(),
            lastAttemptMs = LicenseStore.lastAttemptMs(),
            lastCheckMs = LicenseStore.lastCheckMs(),
            nowMs = System.currentTimeMillis(),
            force = force,
        ) ?: return
        if (!isHubDevice()) return
        mutex.withLock {
            // Re-decide inside the lock: a claim that landed
            // while waiting must not be repeated.
            val key = LicenseStore.installedKey() ?: return@withLock
            val stillDue = activationDue(
                hasKey = true,
                blockedReason = LicenseStore.blockedReason(),
                claimPending = LicenseStore.claimPending(),
                lastAttemptMs = LicenseStore.lastAttemptMs(),
                lastCheckMs = LicenseStore.lastCheckMs(),
                nowMs = System.currentTimeMillis(),
                force = force,
            ) ?: return@withLock
            post(key, stillDue)
        }
    }

    private suspend fun post(
        key: String,
        intent: ActivationIntent,
        activationId: String = LicenseStore.activationId(),
        applyOutcome: Boolean = true,
    ): ActivationOutcome {
        LicenseStore.markAttempt()
        val request = ActivationRequest(
            licenseKey = key,
            activationId = activationId,
            appVersion = appVersion,
            deviceCount = runCatching { deviceCount?.invoke() }.getOrNull(),
            intent = intent,
        )
        val outcome = withContext(Dispatchers.IO) {
            LicenseActivationClient.post(request)
        }
        if (applyOutcome) LicenseStore.applyActivationOutcome(outcome, key)
        return outcome
    }
}
