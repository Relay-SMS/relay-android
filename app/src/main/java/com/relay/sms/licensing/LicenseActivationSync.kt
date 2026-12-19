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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Drives server activation (see [LicenseActivation]): the
 * claim at the moment a key is added, the server-first
 * release when a key is removed, the re-check when the
 * user opens the Relay Pro screen, the retry of an ack
 * owed for a website change the user started, and, only
 * while a key is installed, one check every 30 days.
 * Nothing else contacts the server (Kristin 2026-12-18).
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
     * The user opened the Relay Pro screen: re-check the
     * claim now, so a website renew / plan change they
     * just started is picked up (renewing with the key
     * still installed clears the cancelled countdown), a
     * claim owed from an offline install lands, and an
     * already-cancelled state is shown. A pending
     * cancellation or refund is NOT confirmed here —
     * only Remove confirms those (Kristin 2026-12-19),
     * exactly as the website instructs. Floored by
     * [ACTIVATION_MIN_INTERVAL_MS] inside [activationDue]
     * so re-entering the screen repeatedly cannot hammer
     * the endpoint -- but a floored open retries once when
     * the floor expires instead of silently doing nothing:
     * a check that ran moments before they acted on the
     * website must not swallow the change they came here
     * to see. This explicit screen, adding a key,
     * removing a key, and the 30-day check while a key is
     * installed are the only moments Relay talks to the
     * license server. With no key installed (a retained
     * cancelled grant, say) this contacts nothing:
     * renewing then means re-adding the key.
     */
    fun onProScreenOpened() {
        val scope = scope ?: return
        scope.launch {
            val sinceAttemptMs = System.currentTimeMillis() -
                LicenseStore.lastAttemptMs()
            val waitMs = ACTIVATION_MIN_INTERVAL_MS - sinceAttemptMs
            val checkable = LicenseStore.installedKey() != null &&
                LicenseStore.blockedReason == null &&
                LicenseStore.pendingChangeAck == null
            if (waitMs > 0 && checkable) delay(waitMs)
            runDue(explicit = true)
        }
    }

    /**
     * App resume / network regain: NOT a routine check.
     * Contacts the server only when an ack is owed for a
     * two-phase change this phone already applied (never
     * a cancellation or refund — only Remove confirms
     * those), or when a key is installed and its 30-day
     * check is due; otherwise a no-op that sends nothing.
     * No key installed means this never contacts the
     * server.
     */
    fun onResumeCheck() {
        val monthlyDue = LicenseStore.installedKey() != null &&
            System.currentTimeMillis() - LicenseStore.lastCheckMs() >=
            ACTIVATION_MONTHLY_CHECK_INTERVAL_MS
        if (LicenseStore.pendingChangeAck == null && !monthlyDue) return
        val scope = scope ?: return
        scope.launch { runDue(explicit = false) }
    }

    /**
     * The user just activated (or re-activated) a key: claim
     * it now, immediately, when online. Returns the verdict
     * for the screen's message, or null when this device is
     * not the hub / no key is installed. Offline answers
     * [ActivationOutcome.Unavailable] and the claim stays
     * pending until the Pro screen or 30-day check —
     * a signed key already works locally either way.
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
     * after the user removed the key here. This round is
     * also the confirmation for a website cancellation or
     * refund (Kristin 2026-12-19): when the verdict says a
     * monthly/annual cancellation applies, the key and
     * activation are removed but the paid period is
     * retained, so Pro stays until expiry (and syncs to
     * linked devices as a cancelled grant). A normal
     * remove or a refund retains nothing. Unavailable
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
        // Asked before the lock: on the hub a synced grant
        // can only be stale and must not resurrect Pro after
        // removal; a linked device keeps its hub's grant.
        val hub = isHubDevice()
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
                removeLocal = { outcome ->
                    // Only if it is still the key we released:
                    // a different key installed mid-flight is
                    // not ours to remove.
                    LicenseStore.removeKeyAfterRelease(
                        outcome = outcome,
                        forKey = current,
                        clearSyncedGrant = hub,
                    )
                },
            )
        }
    }

    private suspend fun runDue(explicit: Boolean) {
        activationDue(
            hasKey = LicenseStore.installedKey() != null,
            blockedReason = LicenseStore.blockedReason,
            claimPending = LicenseStore.claimPending(),
            lastAttemptMs = LicenseStore.lastAttemptMs(),
            lastCheckMs = LicenseStore.lastCheckMs(),
            nowMs = System.currentTimeMillis(),
            explicit = explicit,
            pendingChangeAck = LicenseStore.pendingChangeAck != null,
        ) ?: return
        if (!isHubDevice()) return
        mutex.withLock {
            // Re-decide inside the lock: a claim that landed
            // while waiting must not be repeated.
            val key = LicenseStore.installedKey() ?: return@withLock
            val stillDue = activationDue(
                hasKey = true,
                blockedReason = LicenseStore.blockedReason,
                claimPending = LicenseStore.claimPending(),
                lastAttemptMs = LicenseStore.lastAttemptMs(),
                lastCheckMs = LicenseStore.lastCheckMs(),
                nowMs = System.currentTimeMillis(),
                explicit = explicit,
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
        // Prepared two-phase change: this phone has now
        // applied its side in the store above, so ack
        // explicitly at once; only that ack lets the server
        // finalize it. A pending cancellation or refund is
        // the exception (Kristin 2026-12-19): opening the
        // Pro screen / checking must never ack one — only
        // the Remove round confirms those, and the store
        // does not even record them as acks owed. If an ack
        // is lost, the persisted pending ack retries on app
        // resume / network regain, only until it lands.
        val prepared = (outcome as? ActivationOutcome.Claimed)
            ?.pendingChange
        val shouldAck = applyOutcome &&
            intent != ActivationIntent.ACK_CHANGE &&
            intent != ActivationIntent.REMOVE &&
            prepared != null &&
            !isRemoveConfirmedAction(prepared.action) &&
            LicenseStore.pendingChangeAck?.id == prepared.id
        if (shouldAck) {
            return post(key, ActivationIntent.ACK_CHANGE)
        }
        return outcome
    }
}

/**
 * Network-regain trigger for a pending ack / 30-day check
 * (Kristin 2026-12-18): `registerDefaultNetworkCallback`,
 * the same mechanism the client reconnect loop uses — no
 * polling, no new permission (`ACCESS_NETWORK_STATE` is
 * already held via the WorkManager manifest merge). With
 * no ack owed and no 30-day check due the callback sends
 * nothing; it exists so an ack lost offline lands
 * when the network returns instead of timing out. A failed
 * registration only loses this retry — app resume and the
 * Pro screen still apply.
 */
object LicenseNetworkWatcher {

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            LicenseActivationSync.onResumeCheck()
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
