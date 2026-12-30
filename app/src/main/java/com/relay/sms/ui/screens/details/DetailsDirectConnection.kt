/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

// DirectConnectionDisplay lives in this file with the row it drives
// rather than in a file of its own — the file-name rule is
// suppressed for the whole file.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.screens.details

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.direct.DirectExtrasManager
import com.relay.sms.direct.DirectExtrasPolicy
import com.relay.sms.ui.components.RelayGroupScope
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelaySettingRow
import kotlinx.coroutines.delay

/**
 * The Details direct-connection row (Kristin, 2026-12-29): directly
 * under the encryption box, in the same settings group, so the two
 * form a group of two. The row reads "Direct connection" with the
 * live state as its subtitle; tapping it expands a short plain
 * explanation of what direct carries today plus the manual Retry
 * connection button. The plain diagnostic readout at the very
 * bottom of Details is unchanged — this row is the at-a-glance
 * state, that readout stays the why.
 *
 * State source is the existing per-peer snapshot the thread already
 * mirrors for the bottom readout and the composer placeholder
 * ([DirectExtrasManager.diagnostics] via the actions bundle): no
 * new flow, no new polling of the manager. The only timer here
 * re-reads the clock while a reconnect backoff is counting down,
 * so "Reconnecting in N min" stays honest while Details is open.
 *
 * This lives in its own file: the panel file is at Detekt's
 * 35-functions-per-file ceiling, and the row registers its segments
 * into the encryption box's group through [RelayGroupScope] so the
 * group of two keeps one set of outer corners.
 */

/** What the direct row's subtitle shows. Pure, so it is unit-tested. */
internal sealed interface DirectConnectionDisplay {
    /** The channel is open. */
    data object Connected : DirectConnectionDisplay

    /** An offer/answer exchange is in flight. */
    data object Connecting : DirectConnectionDisplay

    /** No channel, and no automatic retry is being spaced out. */
    data object NotConnected : DirectConnectionDisplay

    /**
     * No channel, and the automatic reconnect spacing (the churn
     * backoff, or the failed-setup cooldown) has [minutes] left
     * before the next automatic attempt is due. The retry-after
     * bound comes from the existing snapshot; an attempt still
     * starts from thread activity, exactly as the bottom readout's
     * "Automatic retry after" line already describes.
     */
    data class ReconnectingIn(val minutes: Int) : DirectConnectionDisplay
}

/**
 * The snapshot state → subtitle mapping. DISCONNECTED and FAILED
 * both read as not connected; while their retry-after bound is
 * still ahead they read as reconnecting-in instead, rounded up so
 * the last partial minute never reads as zero.
 */
internal fun directConnectionDisplay(
    status: DirectExtrasManager.DiagnosticStatus,
    nowMs: Long,
): DirectConnectionDisplay = when (status.state) {
    DirectExtrasPolicy.ConnectionState.CONNECTED ->
        DirectConnectionDisplay.Connected
    DirectExtrasPolicy.ConnectionState.CONNECTING ->
        DirectConnectionDisplay.Connecting
    DirectExtrasPolicy.ConnectionState.DISCONNECTED,
    DirectExtrasPolicy.ConnectionState.FAILED,
    -> if (status.retryAfterMs > nowMs) {
        DirectConnectionDisplay.ReconnectingIn(
            minutes = ((status.retryAfterMs - nowMs + 59_999L) / 60_000L)
                .toInt()
                .coerceAtLeast(1),
        )
    } else {
        DirectConnectionDisplay.NotConnected
    }
}

/**
 * Whether the direct row exists at all. Hidden entirely when the
 * "Send extras directly phone-to-phone" toggle is off, for
 * non-Relay contacts, and in groups (direct is 1:1 only). Only an
 * ENCRYPTED peer counts as a Relay contact here: direct signaling
 * rides the encrypted session, so a peer still being checked
 * (PROBING / UNKNOWN) or proven not on Relay (NOT_RELAY) has no
 * direct state to show yet. Client mode hides the LOCAL
 * snapshot — the hub phone owns the channel, so this device's
 * own manager would read "Not connected" even while the hub is
 * connected — but a hub-synced snapshot (the `direct_state`
 * frame, [DirectExtrasManager.DiagnosticStatus.hubSynced])
 * shows: it IS the hub's state, the same one the phone's row
 * renders.
 */
internal fun detailsDirectRowVisible(
    isGroup: Boolean,
    peerState: E2ePeerState?,
    status: DirectExtrasManager.DiagnosticStatus?,
): Boolean =
    !isGroup &&
        peerState == E2ePeerState.ENCRYPTED &&
        status != null &&
        status.directEnabled &&
        (!status.clientMode || status.hubSynced)

/**
 * Whether the manual Retry connection button is live: the same
 * guard the bottom-of-Details retry already used, shared so the
 * two buttons can never disagree. The manager still enforces its
 * own bounds behind the tap (the 30-second manual floor, one offer
 * per tap); this only keeps the button from promising a retry a
 * guard would refuse outright.
 */
internal fun directRetryEnabled(
    status: DirectExtrasManager.DiagnosticStatus,
): Boolean =
    status.directEnabled &&
        // A hub-synced snapshot's Retry rides the
        // `direct_retry` frame to the hub, which enforces
        // its own guards (carrier-safe included — the frame
        // does not carry it, so a stale tap answers
        // `action_result` instead of starting an offer).
        (!status.clientMode || status.hubSynced) &&
        !status.carrierSafeMode &&
        status.peerCapable != false &&
        status.state != DirectExtrasPolicy.ConnectionState.CONNECTING &&
        status.state != DirectExtrasPolicy.ConnectionState.CONNECTED

/**
 * A clock that ticks only while [retryAfterMs] is still ahead, so
 * the reconnecting-in subtitle counts down (and flips to Not
 * connected when the bound passes) without a permanent timer
 * running behind the panel.
 */
@Composable
internal fun rememberDirectNowMs(retryAfterMs: Long): Long {
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retryAfterMs) {
        nowMs = System.currentTimeMillis()
        while (retryAfterMs > nowMs) {
            delay(DIRECT_RECONNECT_TICK_MS)
            nowMs = System.currentTimeMillis()
        }
    }
    return nowMs
}

/**
 * Registers the direct row (and, while [expanded], its explanation
 * + Retry connection segment) into the encryption box's group.
 * The row reuses the Settings direct toggle's globe icon and the
 * grouped row shell, so it reads as part of the same family; the
 * expanded segment follows the encryption box's own expanded rows
 * (plain segment, text at the expanded-row inset).
 */
internal fun RelayGroupScope.directConnectionItems(
    status: DirectExtrasManager.DiagnosticStatus,
    nowMs: Long,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRetryDirect: (() -> Unit)?,
) {
    val display = directConnectionDisplay(status, nowMs)
    item(onClick = onToggle) {
        RelaySettingRow(
            icon = Icons.Outlined.Public,
            title = stringResource(R.string.details_direct_connection_title),
            subtitle = when (display) {
                DirectConnectionDisplay.Connected ->
                    stringResource(R.string.details_direct_connection_connected)
                DirectConnectionDisplay.Connecting ->
                    stringResource(R.string.details_direct_connection_connecting)
                DirectConnectionDisplay.NotConnected ->
                    stringResource(R.string.details_direct_connection_not_connected)
                is DirectConnectionDisplay.ReconnectingIn -> stringResource(
                    R.string.details_direct_connection_reconnecting,
                    display.minutes,
                )
            },
            chevron = true,
        )
    }
    if (expanded) {
        item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.details_direct_connection_explanation,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onRetryDirect != null) {
                    Spacer(Modifier.height(12.dp))
                    RelayPillButton(
                        text = stringResource(
                            R.string.details_direct_connection_retry,
                        ),
                        onClick = onRetryDirect,
                        enabled = directRetryEnabled(status),
                    )
                }
            }
        }
    }
}

/** How often the reconnecting-in subtitle re-reads the clock. */
private const val DIRECT_RECONNECT_TICK_MS = 15_000L
