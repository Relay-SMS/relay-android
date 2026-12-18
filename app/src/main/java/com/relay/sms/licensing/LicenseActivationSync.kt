/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Drives server activation (see [LicenseActivation]): the
 * claim at the moment a key is activated, the opportunistic
 * retry of a claim owed from an offline install, the
 * re-check on app foreground / network regain / the Pro
 * screen (Kristin 2026-12-18: an upgrade, removal or refund
 * on the site and the phone must talk, behind the scenes —
 * prompt only when they can't), and the server-first
 * release when a key is removed.
 *
 * Hub only, checked before every claim/check request: a
 * linked tablet / client (client mode) inherits Pro from
 * the hub phone over the device link and must never claim
 * a separate hub. A standalone tablet is a hub and claims
 * like a phone. The mode is asked fresh each round, so
 * linking or unlinking takes effect without a restart.
 * The one exception is REMOVE: releasing this install's
 * own claim claims nothing, so a device that was a hub
 * before linking can still let its claim go.
 *
 * Installer makes no difference (Kristin 2026-12-18): a
 * Play-installed build runs the same check / disable path
 * as F-Droid / website installs — there is no Play flavor
 * yet, and Manage routing (Play subscriptions vs the Relay
 * account) is the only installer-dependent behaviour.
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

    /** The one network call; a seam so tests can answer
     *  without a server. Production never replaces it. */
    internal var poster: (ActivationRequest) -> ActivationOutcome =
        LicenseActivationClient::post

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
     * App foreground (start / resume) and Pro screen entry:
     * re-checks the claim now so a site-side upgrade or
     * refund lands promptly, floored by
     * [ACTIVATION_MIN_INTERVAL_MS] inside [activationDue] so
     * foregrounding repeatedly cannot hammer the endpoint.
     * Fire-and-forget, behind the scenes; offline changes
     * nothing and a settled claim keeps working.
     */
    fun onForeground(force: Boolean = true) {
        val scope = scope ?: return
        scope.launch { runDue(force) }
    }

    /**
     * A network came back: same floored re-check as
     * foreground. This is what lets a phone that was offline
     * when the plan changed (or the refund landed) catch up
     * the moment it reconnects, without waiting for the
     * next foreground or the daily check.
     */
    fun onNetworkRegained() = onForeground(force = true)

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
     * Removes the key, server first (Kristin 2026-12-18):
     * the release is attempted now and the key is removed
     * locally only after the server acknowledges, so the
     * site never keeps showing this phone as the active hub
     * after the user removed the key here. Unavailable
     * answers [RemoveKeyResult.NEEDS_CONNECTION] and removes
     * nothing — the screen prompts to turn the internet on /
     * open a connection and retry. That prompt is the only
     * one in this flow; a successful removal is silent.
     * The caller shows the busy state while this runs.
     */
    suspend fun removeKeyNow(): RemoveKeyResult {
        if (LicenseStore.installedKey() == null) {
            return RemoveKeyResult.NO_KEY
        }
        return mutex.withLock {
            // Re-read inside the lock: a check landing while
            // waiting may have swapped in a refreshed key —
            // release the key that is actually installed.
            val current = LicenseStore.installedKey()
                ?: return@withLock RemoveKeyResult.NO_KEY
            removeKeyWithRelease(
                release = {
                    post(
                        current,
                        ActivationIntent.REMOVE,
                        applyOutcome = false,
                    )
                },
                removeLocal = {
                    // Only if it is still the key we released:
                    // a different key installed mid-flight is
                    // not ours to remove.
                    if (LicenseStore.installedKey() == current) {
                        LicenseStore.removeKey()
                    }
                },
            )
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
            pendingChangeAck = LicenseStore.pendingChangeAck != null,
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
                pendingChangeAck = LicenseStore.pendingChangeAck != null,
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
            syncVersion = LicenseStore.syncVersion,
            changeId = if (intent == ActivationIntent.ACK_CHANGE) {
                LicenseStore.pendingChangeAck?.id
            } else {
                null
            },
        )
        val outcome = withContext(Dispatchers.IO) { poster(request) }
        if (applyOutcome) LicenseStore.applyActivationOutcome(outcome, key)
        // Prepared two-phase change: this phone has now applied
        // its side (a refund already turned Pro off in the store
        // above), so ack explicitly at once. Only that ack lets
        // the server finalize / send a refund. If it is lost,
        // the persisted pending ack retries on foreground /
        // network regain.
        val prepared = (outcome as? ActivationOutcome.Claimed)
            ?.pendingChange
        val shouldAck = applyOutcome &&
            intent != ActivationIntent.ACK_CHANGE &&
            prepared != null &&
            LicenseStore.pendingChangeAck?.id == prepared.id
        if (shouldAck) {
            return post(key, ActivationIntent.ACK_CHANGE)
        }
        return outcome
    }
}

/**
 * Network-regain trigger for the license re-check (Kristin
 * 2026-12-18): `registerDefaultNetworkCallback`, the same
 * mechanism the client reconnect loop uses — no polling,
 * no new permission (`ACCESS_NETWORK_STATE` is already
 * held via the WorkManager manifest merge). `onAvailable`
 * also fires for the network already up at registration;
 * that first echo is harmless because the check it triggers
 * is floored against the foreground check. A failed
 * registration only loses this trigger — foreground, the
 * Pro screen and the daily check still apply.
 */
object LicenseNetworkWatcher {

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            LicenseActivationSync.onNetworkRegained()
        }
    }

    /** Starts watching. Idempotent; called once at startup. */
    fun start(context: Context) {
        if (registered) return
        val manager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { registered = true }
    }
}
