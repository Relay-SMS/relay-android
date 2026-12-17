/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.client.ClientSyncEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Live per-thread SMS segment count (debug aid, 2026-12-16):
 * ALL SMS segments attributed to this conversation this
 * carrier cycle — plain + encrypted + automatic + media-key;
 * MMS itself is never added to the SMS total. The same
 * per-address attribution the Details line and Diagnostics
 * screen read ([EncryptedSmsCounter.segmentsFor]).
 *
 * Hub mode polls the local counter once a second while the
 * thread is visible — a memory read on this device only,
 * zero SMS. Client mode (tablet) reads the hub's
 * `messaging_diagnostics` frame instead (the tablet's own
 * counter never sends SMS) and asks the hub for a fresh
 * frame once a second over the LAN link — also zero SMS.
 * A hub predating per-address counts sends no map: the pill
 * hides rather than showing a made-up 0.
 */
@HiltViewModel
class ThreadSmsSegmentViewModel @Inject constructor(
    private val counter: EncryptedSmsCounter,
    private val syncEngine: dagger.Lazy<ClientSyncEngine>,
    private val settings: SettingsRepository,
) : ViewModel() {

    /** Segments attributed to [addresses] this cycle (hub mode, local read). */
    fun localSegmentsFor(addresses: Collection<String>): Long =
        counter.segmentsFor(addresses)

    /**
     * The hub's latest diagnostics frame (client mode only;
     * null in hub mode and until the first frame). Gated on
     * the device mode like `ClientCallViewModel.call`, so a
     * hub phone never resolves the client engine graph.
     */
    val hubDiagnostics: StateFlow<SyncProtocol.MessagingDiagnostics?> =
        settings.flow
            .map { it.mode }
            .distinctUntilChanged()
            .flatMapLatest { mode ->
                if (mode != DeviceMode.CLIENT) {
                    flowOf(null)
                } else {
                    syncEngine.get().ui.map { it.messagingDiagnostics }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Ask the hub for fresh counts (client mode; caller gates on it). */
    fun requestHubDiagnostics() {
        syncEngine.get().requestMessagingDiagnostics()
    }
}
