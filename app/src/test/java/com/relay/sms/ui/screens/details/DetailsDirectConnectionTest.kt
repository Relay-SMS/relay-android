/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.direct.DirectExtrasManager
import com.relay.sms.direct.DirectExtrasPolicy
import org.junit.jupiter.api.Test

/**
 * The Details direct-connection row (2026-12-29): when it exists,
 * what its subtitle reads, and when its Retry connection button is
 * live. Pure tables, no Compose harness — the row itself only
 * renders what these decide.
 */
class DetailsDirectConnectionTest {

    private fun status(
        state: DirectExtrasPolicy.ConnectionState =
            DirectExtrasPolicy.ConnectionState.DISCONNECTED,
        peerCapable: Boolean? = true,
        directEnabled: Boolean = true,
        clientMode: Boolean = false,
        hubSynced: Boolean = false,
        carrierSafeMode: Boolean = false,
        retryAfterMs: Long = 0L,
    ) = DirectExtrasManager.DiagnosticStatus(
        state = state,
        peerCapable = peerCapable,
        directEnabled = directEnabled,
        clientMode = clientMode,
        hubSynced = hubSynced,
        carrierSafeMode = carrierSafeMode,
        retryAfterMs = retryAfterMs,
    )

    @Test
    fun `row shows for an encrypted 1-1 peer with direct on`() {
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(),
            ),
        ).isTrue()
    }

    @Test
    fun `row hides when the direct toggle is off`() {
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(directEnabled = false),
            ),
        ).isFalse()
    }

    @Test
    fun `row hides for non-Relay and unchecked peers`() {
        for (peerState in listOf(
            E2ePeerState.NOT_RELAY,
            E2ePeerState.UNKNOWN,
            E2ePeerState.PROBING,
            null,
        )) {
            assertThat(
                detailsDirectRowVisible(
                    isGroup = false,
                    peerState = peerState,
                    status = status(),
                ),
            ).isFalse()
        }
    }

    @Test
    fun `row hides in groups and client mode and without a snapshot`() {
        assertThat(
            detailsDirectRowVisible(
                isGroup = true,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(),
            ),
        ).isFalse()
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(clientMode = true),
            ),
        ).isFalse()
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = null,
            ),
        ).isFalse()
    }

    @Test
    fun `row shows in client mode for a hub-synced snapshot`() {
        // Direct-state sync: the tablet renders the hub's
        // state through the same row. The toggle-off frame
        // still hides it, and groups/non-Relay still hide it.
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(clientMode = true, hubSynced = true),
            ),
        ).isTrue()
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(
                    clientMode = true,
                    hubSynced = true,
                    directEnabled = false,
                ),
            ),
        ).isFalse()
        assertThat(
            detailsDirectRowVisible(
                isGroup = true,
                peerState = E2ePeerState.ENCRYPTED,
                status = status(clientMode = true, hubSynced = true),
            ),
        ).isFalse()
        assertThat(
            detailsDirectRowVisible(
                isGroup = false,
                peerState = E2ePeerState.NOT_RELAY,
                status = status(clientMode = true, hubSynced = true),
            ),
        ).isFalse()
    }

    @Test
    fun `connected and connecting read as themselves`() {
        assertThat(
            directConnectionDisplay(
                status(state = DirectExtrasPolicy.ConnectionState.CONNECTED),
                nowMs = 1_000L,
            ),
        ).isEqualTo(DirectConnectionDisplay.Connected)
        assertThat(
            directConnectionDisplay(
                status(state = DirectExtrasPolicy.ConnectionState.CONNECTING),
                nowMs = 1_000L,
            ),
        ).isEqualTo(DirectConnectionDisplay.Connecting)
    }

    @Test
    fun `disconnected and failed without a future bound read not connected`() {
        assertThat(
            directConnectionDisplay(status(), nowMs = 1_000L),
        ).isEqualTo(DirectConnectionDisplay.NotConnected)
        assertThat(
            directConnectionDisplay(
                status(
                    state = DirectExtrasPolicy.ConnectionState.FAILED,
                    retryAfterMs = 1_000L,
                ),
                nowMs = 1_000L,
            ),
        ).isEqualTo(DirectConnectionDisplay.NotConnected)
    }

    @Test
    fun `backoff bound ahead reads reconnecting in rounded-up minutes`() {
        // 12 minutes exactly.
        assertThat(
            directConnectionDisplay(
                status(retryAfterMs = 1_000L + 12L * 60_000L),
                nowMs = 1_000L,
            ),
        ).isEqualTo(DirectConnectionDisplay.ReconnectingIn(minutes = 12))
        // A partial last minute still counts as a minute, never zero.
        assertThat(
            directConnectionDisplay(
                status(
                    state = DirectExtrasPolicy.ConnectionState.FAILED,
                    retryAfterMs = 1_000L + 30_000L,
                ),
                nowMs = 1_000L,
            ),
        ).isEqualTo(DirectConnectionDisplay.ReconnectingIn(minutes = 1))
    }

    @Test
    fun `retry is live only when no guard refuses it`() {
        assertThat(directRetryEnabled(status())).isTrue()
        // Unknown capability still retries: the manager refreshes it.
        assertThat(directRetryEnabled(status(peerCapable = null))).isTrue()
        assertThat(
            directRetryEnabled(status(directEnabled = false)),
        ).isFalse()
        assertThat(directRetryEnabled(status(clientMode = true))).isFalse()
        // A hub-synced snapshot's Retry rides to the hub.
        assertThat(
            directRetryEnabled(status(clientMode = true, hubSynced = true)),
        ).isTrue()
        assertThat(
            directRetryEnabled(
                status(
                    clientMode = true,
                    hubSynced = true,
                    state = DirectExtrasPolicy.ConnectionState.CONNECTED,
                ),
            ),
        ).isFalse()
        assertThat(
            directRetryEnabled(status(carrierSafeMode = true)),
        ).isFalse()
        assertThat(directRetryEnabled(status(peerCapable = false))).isFalse()
        assertThat(
            directRetryEnabled(
                status(state = DirectExtrasPolicy.ConnectionState.CONNECTING),
            ),
        ).isFalse()
        assertThat(
            directRetryEnabled(
                status(state = DirectExtrasPolicy.ConnectionState.CONNECTED),
            ),
        ).isFalse()
    }
}
