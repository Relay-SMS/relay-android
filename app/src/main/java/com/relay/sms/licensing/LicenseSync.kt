/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * Entitlement sync over the device link: the hub phone is the source of
 * truth, and its Pro/Cloud grant rides to linked devices (tablet,
 * desktop) as a `license_entitlement` frame after every snapshot and
 * live whenever it changes (trial started, key activated/removed,
 * expiry). The frame carries only the grant — never the license key —
 * over the already authenticated, encrypted link. A free grant is a
 * real state: it clears a previous grant on the receiver.
 *
 * A retained cancelled grant (key removed to confirm a
 * website cancellation, paid period still running) rides
 * the same frame as any paid grant: pro, plan, expiry and
 * `cancel_at_period_end` true, so tablet/desktop show the
 * same Monthly/Annual days-left card until expiry.
 */
object LicenseSync {

    /**
     * The frame for this device's current grant: its own
     * Pro/Cloud state and when it ends, plus the hub trial
     * identity. A trial on the phone grants Pro to linked
     * devices too — the trial is of the whole product.
     */
    fun currentFrame(): String {
        val current = ProEntitlement.current
        return SyncProtocol.encodeLicenseEntitlement(
            SyncProtocol.LicenseEntitlement(
                pro = current.pro,
                cloud = current.cloud,
                expiresAtMs = current.expiresAtMs,
                trialUsed = current.trialUsed,
                trialEndsAtMs = current.trialEndsAtMs,
                plan = current.plan,
                grantSource = when {
                    !current.pro -> null
                    current.source == EntitlementSource.TRIAL -> "trial"
                    else -> "paid"
                },
                cancelAtPeriodEnd = current.pro && current.cancelAtPeriodEnd,
            ),
        )
    }

    /**
     * Live collector for one sync session: the first emission is the
     * baseline (the snapshot sends the grant itself), every later
     * change pushes a fresh frame.
     */
    suspend fun collect(send: suspend (String) -> Unit) {
        ProEntitlement.state
            .map {
                listOf<Any?>(
                    it.pro,
                    it.cloud,
                    it.expiresAtMs,
                    it.trialUsed,
                    it.trialEndsAtMs,
                    it.plan,
                    it.source,
                    it.cancelAtPeriodEnd,
                )
            }
            .distinctUntilChanged()
            .drop(1)
            .collect { send(currentFrame()) }
    }

    /** Applies a grant received from the hub phone (client mode). */
    fun apply(frame: SyncProtocol.LicenseEntitlement) {
        LicenseStore.applySynced(
            pro = frame.pro,
            cloud = frame.cloud,
            expiresAtMs = frame.expiresAtMs,
            trialUsed = frame.trialUsed,
            trialEndsAtMs = frame.trialEndsAtMs,
            plan = frame.plan,
            grantSource = frame.grantSource,
            cancelAtPeriodEnd = frame.cancelAtPeriodEnd,
        )
    }
}
