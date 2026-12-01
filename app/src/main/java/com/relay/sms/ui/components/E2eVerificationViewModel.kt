/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eAccountManager
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eSafetyNumber
import com.relay.sms.sync.client.ClientActionSender
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the [E2eVerificationSheet]: derives the 60-digit safety
 * number for one peer (our identity keys + the peer's stored bundle
 * keys, via [E2eSafetyNumber]) and owns the local verified flag.
 *
 * The number is re-derived on every [open]: a key change between
 * two openings must show the new number, never a cached one. The
 * verified flag is never sent to the peer — it is a local trust
 * marker, not part of the key exchange (design §5.2). It IS synced
 * to the user's own linked devices over the encrypted device link
 * (round 42), so the desktop shows the same verified state as the
 * phone. Nothing here logs keys, numbers or addresses (§8.3).
 *
 * Gap 8 — client mode (a linked device): the tablet holds no
 * keys and never derives a number. The sheet shows the hub's
 * mirrored safety number instead (gap 3 mirrors the phone's
 * formatted number + verified flag into the local peer row —
 * [E2ePeerRepository.mirrorSafetyNumbers]), and marking /
 * unmarking verified rides the `set_e2e_verified` frame to the
 * hub ([ClientActionSender.setE2eVerified]) instead of the local
 * store. The hub path below is unchanged.
 */
@HiltViewModel
class E2eVerificationViewModel @Inject constructor(
    private val peerRepository: E2ePeerRepository,
    private val accountManager: E2eAccountManager,
    private val settings: AppSettingsSource,
    private val actionSender: ClientActionSender,
    @IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    @Stable
    data class UiState(
        /** The 60-digit safety number (12 groups of 5), null until loaded. */
        val safetyNumber: String? = null,
        /** The peer is marked verified (local flag). */
        val verified: Boolean = false,
        /** The number is still loading. */
        val loading: Boolean = true,
        /** The number could not be derived (no peer keys, bad keys). */
        val loadFailed: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** The peer this sheet verifies (normalized address). */
    private var currentAddress: String? = null

    /** True while the sheet is open on a linked device (set by [open]). */
    private var clientMode: Boolean = false

    /**
     * Loads the safety number for [address]. Called from the sheet's
     * `LaunchedEffect(address)` — opening the sheet for a new peer,
     * or re-opening it after a key change, always re-derives.
     */
    fun open(address: String) {
        currentAddress = address
        _state.value = UiState()
        viewModelScope.launch(io) {
            clientMode = isClientMode()
            val loaded = runCatching { loadSafetyNumber(address, clientMode) }.getOrNull()
            _state.value = if (loaded == null) {
                UiState(loading = false, loadFailed = true)
            } else {
                UiState(
                    safetyNumber = loaded.first,
                    verified = loaded.second,
                    loading = false,
                )
            }
        }
    }

    /** Marks the current peer verified (no confirm — the flag is a local trust marker). */
    fun markVerified() {
        setVerifiedFlag(true)
    }

    /** Clears the current peer's verified flag (no confirm). */
    fun removeVerification() {
        setVerifiedFlag(false)
    }

    /**
     * Applies [verified] for the current peer: in client mode via
     * the hub (`set_e2e_verified` — the collector's re-send of the
     * full safety-number set is the confirmation, and the sheet's
     * flag flips on success; a refusal or an offline link leaves
     * the flag as-is and the user can tap again), in hub mode via
     * the local store, as before.
     */
    private fun setVerifiedFlag(verified: Boolean) {
        val address = currentAddress ?: return
        viewModelScope.launch(io) {
            if (clientMode) {
                val outcome = runCatching { actionSender.setE2eVerified(address, verified) }
                    .getOrNull()
                if (outcome is Outcome.Success) {
                    _state.update { it.copy(verified = verified) }
                }
            } else {
                runCatching { peerRepository.setVerified(address, verified) }.onSuccess {
                    _state.update { it.copy(verified = verified) }
                }
            }
        }
    }

    /**
     * Derives the safety number, or null when it cannot be derived:
     * no peer row, no stored keys, keys that do not decode, or keys
     * of the wrong length. The caller turns null into the
     * load-failed state. The account is only touched once the peer
     * is known to hold keys — opening the sheet for a keyless peer
     * must not create an identity.
     *
     * Gap 8 — in client mode the number is NOT derived (the
     * tablet holds no keys): the mirrored formatted number from
     * the peer row is shown verbatim, with its mirrored verified
     * flag. Null when the hub has not mirrored a number for this
     * peer yet — the sheet shows its load-failed state.
     */
    private suspend fun loadSafetyNumber(address: String, clientMode: Boolean): Pair<String, Boolean>? {
        val peer = peerRepository.getPeer(address) ?: return null
        return if (clientMode) {
            peer.safetyNumber?.let { it to peer.verified }
        } else {
            deriveSafetyNumber(peer)
        }
    }

    /**
     * The hub-mode half of [loadSafetyNumber]: derives the number
     * from the peer's stored bundle keys. Split out so
     * [loadSafetyNumber] stays under Detekt's return cap.
     */
    private suspend fun deriveSafetyNumber(peer: E2ePeerEntity): Pair<String, Boolean>? {
        val curveKey = peer.theirCurveKey ?: return null
        val edKey = peer.theirEdKey ?: return null
        val ours = accountManager.identityKeys()
        val number = E2eSafetyNumber.deriveForPeer(ours, curveKey, edKey) ?: return null
        return number to peer.verified
    }

    /** The device mode, read the same way the client sender reads it. */
    private suspend fun isClientMode(): Boolean =
        (settings.hydratedOrNull() ?: AppSettings()).mode == DeviceMode.CLIENT
}
