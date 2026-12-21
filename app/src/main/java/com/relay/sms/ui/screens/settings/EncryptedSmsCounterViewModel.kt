/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import com.relay.sms.data.carrier.BatteryDiagnostics
import com.relay.sms.data.carrier.BatterySnapshot
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.carrier.EncryptedSmsSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * The encrypted-SMS segment counter (Settings → Advanced, and the
 * per-conversation line at the bottom of Details). Local-only
 * diagnostic; see [EncryptedSmsCounter] for the exact semantics.
 * The snapshot refreshes when a screen asks, so segments sent
 * while the screen was closed are included on return.
 */
@HiltViewModel
class EncryptedSmsCounterViewModel @Inject constructor(
    private val counter: EncryptedSmsCounter,
    @ApplicationContext context: Context,
) : ViewModel() {

    private val battery = BatteryDiagnostics.get(context)

    private val _snapshot = MutableStateFlow(counter.snapshot())

    /** This month's totals, as of the last [refresh]. */
    val snapshot: StateFlow<EncryptedSmsSnapshot> = _snapshot

    private val _batterySnapshot = MutableStateFlow(battery.snapshot())

    /** Device battery + Relay activity since the last reset. */
    val batterySnapshot: StateFlow<BatterySnapshot> = _batterySnapshot

    fun refresh() {
        _snapshot.value = counter.snapshot()
        _batterySnapshot.value = battery.snapshot()
    }

    /** Resets the SMS counts and the battery measurement together. */
    fun reset() {
        counter.reset()
        battery.reset()
        refresh()
    }

    /** Sets the carrier-cycle reset day of month (counts kept). */
    fun setResetDay(day: Int) {
        counter.setResetDay(day)
        refresh()
    }

    /** Segments attributed to [addresses] this month (group = sum of members). */
    fun segmentsFor(addresses: Collection<String>): Long = counter.segmentsFor(addresses)
}
