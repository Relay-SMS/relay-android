/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.ext.formatPhoneNumberForDisplay
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eAccountManager
import com.relay.sms.e2e.E2eDisplayFormat
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.system.scheduler.AutoProbeSweepWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the [EncryptionScreen] (Settings → Security & Privacy →
 * Encryption, design §7.1): our own fingerprint (the Curve25519
 * identity key, grouped hex) and the verified contacts, live.
 *
 * Viewing the fingerprint creates the identity lazily (via
 * [E2eAccountManager.identityKeys]) — viewing it is an E2E use, so
 * that is expected. The screen is hub-only (the row is hidden on a
 * linked device), so a client never creates an identity here.
 * Nothing here logs keys or addresses (§8.3).
 *
 * When the identity fails to load, the failure is surfaced, not
 * swallowed: [UiState.fingerprintError] carries the reason (see
 * [E2eDisplayFormat.describeFailure]) and the failure is recorded
 * in the local error log ([E2eFailureRecorder]) — round 38 showed
 * a missing fingerprint with no trace of why, and the next device
 * test must be able to say which step failed.
 *
 * Round 40 — the screen also carries the discovery toggle
 * ([UiState.autoDiscoverRelayContacts]): automatic Relay discovery
 * (outbound probing), default OFF since round 63 (opt-in). OFF
 * stops this phone sending probes; inbound handshakes stay active.
 *
 * GAP 11 — on a linked device the discovery toggle hides
 * ([UiState.isClientMode]): the hub owns probing, and the tablet
 * never acts on the local setting, so the switch would be a dead
 * control. Typing, presence and read receipts stay — they gate
 * what the tablet itself sends through the hub.
 *
 * The plaintext-storage toggle ([UiState.plaintextSystemStorage],
 * "Keep encrypted texts readable in Android storage") moved
 * here from Settings → Sending → Relay only (2026-12-30): same
 * setting, default ON, hidden in client mode like discovery
 * (Sending hid there too; the hub owns Android's SMS storage).
 */
@HiltViewModel
class EncryptionSettingsViewModel @Inject constructor(
    private val peerRepository: E2ePeerRepository,
    private val accountManager: E2eAccountManager,
    private val contactRepository: ContactRepository,
    private val recorder: E2eFailureRecorder,
    private val settings: AppSettingsSource,
    @IoDispatcher private val io: CoroutineDispatcher,
    /**
     * Avatar fallback (2026-12-05), name half — the pushed Relay
     * profiles, so a verified peer with no contact name shows
     * their Relay name here instead of the bare number.
     * Nullable with a null default so existing tests keep
     * compiling; Hilt provides the real store.
     */
    private val peerProfileStore: PeerProfileStore? = null,
    /**
     * Kicks the saved-contacts auto-probe sweep when discovery
     * turns on. Nullable with a null default so existing tests
     * keep compiling; Hilt provides the application context.
     */
    @ApplicationContext private val appContext: Context? = null,
) : ViewModel() {

    /** One verified contact: the peer address plus its display name. */
    @Stable
    data class VerifiedContact(
        /** The peer's normalized address. */
        val address: String,
        /** Contact name, or the formatted number when unknown. */
        val displayName: String,
    )

    @Stable
    data class UiState(
        /** Our fingerprint (grouped hex), null until loaded. */
        val fingerprint: String? = null,
        /** True once the identity load has finished, success or failure. */
        val fingerprintLoaded: Boolean = false,
        /**
         * Why the fingerprint failed to load, null on success or
         * while loading (see [E2eDisplayFormat.describeFailure]).
         * Never carries keys, addresses, or PII.
         */
        val fingerprintError: String? = null,
        /** The verified contacts, most recently updated first. */
        val verifiedContacts: List<VerifiedContact> = emptyList(),
        /**
         * Automatic Relay discovery (outbound probing), default OFF
         * since round 63 (opt-in — the probe shows up as a garbled
         * text on an iPhone, so fresh installs never auto-probe
         * until the user turns this on). OFF stops this phone
         * sending probes; inbound handshakes stay active, so
         * encryption still starts when the other side initiates.
         */
        val autoDiscoverRelayContacts: Boolean = false,
        /**
         * GAP 11 — true on a linked device (tablet / SIM-less
         * phone): the hub owns probing, so the auto-discover
         * toggle hides there (see [EncryptionScreen]). Typing,
         * presence and read receipts stay — they gate what this
         * device sends through the hub.
         */
        val isClientMode: Boolean = false,
        /**
         * Round 62 — typing indicators (Relay-to-Relay, data SMS),
         * ON by default. A sending-only toggle (round 72 — see
         * [com.relay.sms.domain.settings.EncryptionSettings
         * .typingIndicators]). Round 67 — back here from Settings →
         * Sending (round 65 moved it there; typing only works
         * Relay-to-Relay, so Encryption is the clearer home).
         */
        val typingIndicators: Boolean = true,
        /**
         * Round 67 — presence / last-active (Relay-to-Relay, data
         * SMS), ON by default. A sending-only toggle (round 72),
         * like typing (see [com.relay.sms.domain.settings
         * .EncryptionSettings.presenceIndicators]).
         */
        val presenceIndicators: Boolean = true,
        /**
         * Round 68 — read receipts (Relay-to-Relay, data SMS),
         * ON by default. A SEPARATE toggle from presence: it
         * controls whether this phone SENDS read receipts (see
         * [com.relay.sms.domain.settings.EncryptionSettings
         * .readReceipts]).
         */
        val readReceipts: Boolean = true,
        /** Avatar SMS fallback, OFF by default (2026-12-15). */
        val avatarSmsFallback: Boolean = false,
        /**
         * Plaintext system storage, ON by default (2026-12-29;
         * toggle moved to this screen 2026-12-30): encrypted
         * texts also leave a readable copy in Android's SMS
         * storage. See [com.relay.sms.domain.settings
         * .EncryptionSettings.plaintextSystemStorage].
         */
        val plaintextSystemStorage: Boolean = true,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        viewModelScope.launch(io) {
            val result = runCatching { accountManager.identityKeys() }
            val keys = result.getOrNull()
            if (keys != null) {
                _state.update {
                    it.copy(
                        fingerprint = E2eDisplayFormat.formatFingerprint(keys.curve25519),
                        fingerprintLoaded = true,
                    )
                }
            } else {
                val error = result.exceptionOrNull()
                if (error != null) {
                    recorder.record("e2e-fingerprint", error)
                }
                _state.update {
                    it.copy(
                        fingerprintLoaded = true,
                        fingerprintError = error?.let { E2eDisplayFormat.describeFailure(it) },
                    )
                }
            }
        }
        viewModelScope.launch(io) {
            combine(
                peerRepository.observeVerifiedPeers(),
                peerProfileStore?.flow ?: flowOf(emptyMap()),
                settings.flow,
            ) { peers, profiles, appSettings ->
                Triple(peers, profiles, appSettings.conversations.useAddressBookPhotos)
            }.collect { (peers, profiles, useAddressBook) ->
                val contacts = peers.map { peer ->
                    val name = PeerProfileResolver.resolveName(
                        useAddressBook,
                        contactRepository.lookupByPhone(peer.address)?.displayName,
                        profiles[peer.address.canonicalPhone()]?.displayName,
                    ) ?: peer.address.formatPhoneNumberForDisplay()
                    VerifiedContact(address = peer.address, displayName = name)
                }
                _state.update { it.copy(verifiedContacts = contacts) }
            }
        }
        viewModelScope.launch(io) {
            settings.flow.collect { appSettings ->
                val autoDiscover = appSettings.encryption.autoDiscoverRelayContacts
                val typing = appSettings.encryption.typingIndicators
                val presence = appSettings.encryption.presenceIndicators
                val receipts = appSettings.encryption.readReceipts
                val avatarFallback = appSettings.encryption.avatarSmsFallback
                val plaintextStorage = appSettings.encryption.plaintextSystemStorage
                val clientMode = appSettings.mode == DeviceMode.CLIENT
                _state.update {
                    it.copy(
                        autoDiscoverRelayContacts = autoDiscover,
                        typingIndicators = typing,
                        presenceIndicators = presence,
                        readReceipts = receipts,
                        avatarSmsFallback = avatarFallback,
                        plaintextSystemStorage = plaintextStorage,
                        isClientMode = clientMode,
                    )
                }
            }
        }
    }

    /** Flips automatic Relay discovery (outbound probing only). */
    fun setAutoDiscoverRelayContacts(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(autoDiscoverRelayContacts = enabled),
                )
            }
            // Turning discovery on starts the saved-contacts sweep
            // right away instead of waiting for the next cold start.
            if (enabled) {
                appContext?.let { AutoProbeSweepWorker.scheduleInitial(it) }
            }
        }
    }

    /**
     * Flips plaintext system storage (whether encrypted texts
     * also leave a readable copy in Android's SMS storage).
     * The same write the Sending toggle made before the move.
     */
    fun setPlaintextSystemStorage(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(
                        plaintextSystemStorage = enabled,
                    ),
                )
            }
        }
    }

    /** Flips typing indicators (whether this phone SENDS them). */
    fun setTypingIndicators(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(typingIndicators = enabled),
                )
            }
        }
    }

    /** Flips presence / last-active (whether this phone SENDS it). */
    fun setPresenceIndicators(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(presenceIndicators = enabled),
                )
            }
        }
    }

    /** Flips the avatar SMS fallback (whether avatar chunks may go by SMS). */
    fun setAvatarSmsFallback(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(avatarSmsFallback = enabled),
                )
            }
        }
    }

    /** Flips read receipts (whether this phone SENDS them). */
    fun setReadReceipts(enabled: Boolean) {
        viewModelScope.launch(io) {
            settings.update {
                it.copy(
                    encryption = it.encryption.copy(readReceipts = enabled),
                )
            }
        }
    }
}
