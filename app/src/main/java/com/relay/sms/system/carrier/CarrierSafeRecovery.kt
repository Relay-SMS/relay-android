/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eNoticeStore
import timber.log.Timber
import javax.inject.Inject

/**
 * Turns Carrier-safe mode back off by itself once the line
 * demonstrably works again (Kristin 2026-12-15). Relay
 * never sends a test text to find out: recovery evidence is
 * a delivery report for a user SMS sent after the carrier
 * notice, a peer read receipt covering an outgoing message
 * sent after the notice, an accepted user SMS followed by a
 * quiet grace period with no fresh notice, or the
 * automatic-traffic cooldown expiring — see
 * [CarrierBlockStore.recoveryDue].
 *
 * Ending an episode clears BOTH halves of the state: the
 * timed pause in [CarrierBlockStore] and the persisted
 * carrier-blocked notices the thread banner / in-thread pill
 * (and their desktop/tablet mirrors) key off. Clearing only
 * the pause left the banner claiming signals were paused
 * until the original 24-hour expiry while presence and read
 * receipts were already flowing (Kristin, 2026-12-15: Mint
 * SMS cap lifted, texting fine, Carrier-safe toggle off,
 * banner still showing).
 *
 * Hub only: a linked tablet/desktop mirrors the hub's
 * Carrier-safe setting and must not decide recovery from
 * its own (non-carrier) state. Manual Carrier-safe with no
 * carrier episode is left alone by [check]; an explicit
 * manual off clears through [clearEpisode].
 */
class CarrierSafeRecovery @Inject constructor(
    private val settings: AppSettingsSource,
    private val store: CarrierBlockStore,
    private val noticeStore: E2eNoticeStore?,
) {

    /** Hand-constructed callers/tests without a notice store. */
    constructor(
        settings: AppSettingsSource,
        store: CarrierBlockStore,
    ) : this(settings, store, null)

    /** Records radio acceptance of a user-authored SMS. */
    fun recordUserSmsSentOk(now: Long = System.currentTimeMillis()) {
        runCatching { store.recordUserSmsSentOk(now) }
            .onFailure { Timber.w(it, "Carrier recovery candidate failed") }
    }

    /**
     * Checks recovery evidence and, when due, clears the
     * episode pauses and notices and turns Carrier-safe off
     * (which syncs to linked devices like any settings
     * change). [deliveredMessageAt] is the send time of a
     * message proven through after the notice — a delivery
     * report, or the watermark of a peer read receipt.
     * Returns true when an episode was cleared.
     */
    suspend fun check(
        now: Long = System.currentTimeMillis(),
        deliveredMessageAt: Long? = null,
    ): Boolean {
        if (!store.recoveryDue(now, deliveredMessageAt)) return false
        val current = settings.hydratedOrNull() ?: return false
        if (current.mode == DeviceMode.CLIENT) return false
        if (current.sending.carrierSafeMode) {
            settings.update { snapshot ->
                if (snapshot.sending.carrierSafeMode) {
                    snapshot.copy(
                        sending = snapshot.sending.copy(
                            carrierSafeMode = false,
                        ),
                    )
                } else {
                    snapshot
                }
            }
        }
        clearEpisode(now)
        Timber.i("Carrier-safe auto-recovered; automatic traffic resumed")
        return true
    }

    /**
     * Ends the episode unconditionally: timed pauses lift and
     * carrier-blocked banner/pill notices are deleted (the
     * deletion syncs to desktop/tablet). Used by automatic
     * recovery and by the user deliberately turning
     * Carrier-safe off on the phone or a linked device. No
     * traffic is sent to mark the clear, so nothing bursts on
     * recovery; a fresh carrier notice re-enters cooldown
     * normally.
     */
    suspend fun clearEpisode(now: Long = System.currentTimeMillis()) {
        store.clearCarrierSafeEpisode(now)
        runCatching { noticeStore?.clearCarrierBlocked() }
            .onFailure { Timber.w(it, "Carrier-blocked notice clear failed") }
    }

    /**
     * Self-heal for a stale banner: Carrier-safe is already
     * off (manual off or auto-recovery on an older build) but
     * the timed pause and/or banner notices were never
     * cleared. Thread open and app start call this; when the
     * hub's toggle is off, the episode state must match it.
     * A notice fresher than [RECONCILE_FRESH_GUARD_MS] is
     * left alone — the gate records the pause a beat before
     * it flips Carrier-safe on, and reconciling inside that
     * beat would undo a brand-new episode. Returns true when
     * stale state was cleared.
     */
    suspend fun reconcileCarrierSafeOff(
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val current = settings.hydratedOrNull()
        val lastNotice = store.lastNoticeAt()
        val freshEpisode = lastNotice > 0L &&
            now - lastNotice < RECONCILE_FRESH_GUARD_MS &&
            store.isAutomaticBlocked(now)
        val stale = current != null &&
            current.mode != DeviceMode.CLIENT &&
            !current.sending.carrierSafeMode &&
            !freshEpisode
        if (stale) clearEpisode(now)
        return stale
    }

    companion object {
        /**
         * How fresh a carrier notice must be for
         * [reconcileCarrierSafeOff] to leave it alone (the
         * record-pause-then-enable-mode beat in the notice
         * gate). Far shorter than any real manual-off delay.
         */
        const val RECONCILE_FRESH_GUARD_MS: Long = 60_000L
    }
}
