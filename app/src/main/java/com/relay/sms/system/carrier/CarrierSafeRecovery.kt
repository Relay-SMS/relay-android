/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import timber.log.Timber

/**
 * Turns Carrier-safe mode back off by itself once the line
 * demonstrably works again (Kristin 2026-12-15). Relay
 * never sends a test text to find out: recovery evidence is
 * a delivery report for a user SMS sent after the carrier
 * notice, an accepted user SMS followed by a quiet grace
 * period with no fresh notice, or the automatic-traffic
 * cooldown expiring — see [CarrierBlockStore.recoveryDue].
 *
 * Hub only: a linked tablet/desktop mirrors the hub's
 * Carrier-safe setting and must not decide recovery from
 * its own (non-carrier) state. Manual Carrier-safe with no
 * carrier episode is left alone.
 */
class CarrierSafeRecovery(
    private val settings: AppSettingsSource,
    private val store: CarrierBlockStore,
) {

    /** Records radio acceptance of a user-authored SMS. */
    fun recordUserSmsSentOk(now: Long = System.currentTimeMillis()) {
        runCatching { store.recordUserSmsSentOk(now) }
            .onFailure { Timber.w(it, "Carrier recovery candidate failed") }
    }

    /**
     * Checks recovery evidence and, when due, clears the
     * episode pauses and turns Carrier-safe off (which syncs
     * to linked devices like any settings change). Returns
     * true when an episode was cleared.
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
        store.clearCarrierSafeEpisode(now)
        Timber.i("Carrier-safe auto-recovered; automatic traffic resumed")
        return true
    }
}
