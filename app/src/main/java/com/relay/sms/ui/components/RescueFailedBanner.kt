/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R

/**
 * Rescue-failed warning (Kristin 2026-12-22): shared
 * [RelayWarningCard] above the composer, Details as the filled
 * pill, X dismisses for the open incident.
 */
@Composable
fun RescueFailedBanner(
    onOpenDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    RelayWarningCard(
        icon = Icons.Outlined.Lock,
        title = stringResource(R.string.warning_card_encryption_title),
        body = stringResource(R.string.e2e_rescue_failed_banner),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        onDismiss = onDismiss,
        primaryActionText = stringResource(
            R.string.e2e_rescue_failed_open_details,
        ),
        onPrimaryAction = onOpenDetails,
    )
}

/**
 * Carrier-cooldown warning (Kristin 2026-12-22): same shared
 * card. No X: cooldown is an ongoing state, so the card stays
 * until it clears; Details opens the explanation dialog.
 */
@Composable
fun CarrierCooldownBanner(onDetails: () -> Unit) {
    RelayWarningCard(
        icon = Icons.Outlined.WarningAmber,
        title = stringResource(R.string.carrier_cooldown_title),
        body = stringResource(R.string.carrier_cooldown_banner_body),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        primaryActionText = stringResource(
            R.string.e2e_rescue_failed_open_details,
        ),
        onPrimaryAction = onDetails,
    )
}
