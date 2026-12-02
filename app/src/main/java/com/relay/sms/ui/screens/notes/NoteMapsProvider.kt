/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.MapsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The maps provider for smart actions in one note thread,
 * extracted from [NoteThreadViewModel] so the ViewModel stays under
 * Detekt's LargeClass (600 LOC) threshold: mirroring the provider
 * from settings (like [com.relay.sms.ui.screens.thread.ThreadViewModel]'s),
 * and the first-map-tap sheet's choice / dismissal. No settings
 * (tests) → the defaults stand and the provider prompt never shows.
 *
 * The provider state lives in the ViewModel's
 * [NoteThreadViewModel.UiState] and is updated through
 * [onMapsState].
 */
class NoteMapsProvider(
    private val scope: CoroutineScope,
    private val settings: AppSettingsSource?,
    private val onMapsState: (MapsProvider, Boolean) -> Unit,
) {
    /**
     * Round 60 (k) — starts mirroring the maps provider from the
     * same settings snapshot the thread reads.
     */
    fun observeSettings() {
        val settingsSource = settings ?: return
        scope.launch {
            settingsSource.state.collect { snapshot ->
                onMapsState(
                    snapshot.smartActions.mapsProvider,
                    snapshot.smartActions.mapsProviderAsked,
                )
            }
        }
    }

    /**
     * Round 60 (k) — the first-map-tap sheet's choice, mirroring
     * [com.relay.sms.ui.screens.thread.ThreadViewModel.setMapsProvider]: save the provider and
     * mark it explicitly chosen, so the sheet never shows again.
     * No settings (tests) → no-op.
     */
    fun setMapsProvider(provider: MapsProvider) {
        val settingsSource = settings ?: return
        scope.launch {
            settingsSource.update {
                it.copy(
                    smartActions = it.smartActions.copy(
                        mapsProvider = provider,
                        mapsProviderAsked = true,
                        mapsProviderUpdatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /**
     * Round 60 (k) — the first-map-tap sheet dismissed without
     * choosing, mirroring
     * [com.relay.sms.ui.screens.thread.ThreadViewModel.markMapsProviderAsked]:
     * mark the provider as asked (the sheet never re-prompts)
     * without changing the provider itself. No settings (tests)
     * → no-op.
     */
    fun markMapsProviderAsked() {
        val settingsSource = settings ?: return
        scope.launch {
            settingsSource.update {
                it.copy(
                    smartActions = it.smartActions.copy(mapsProviderAsked = true),
                )
            }
        }
    }
}
