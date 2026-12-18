/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue

/**
 * Rescue-failed banner (Kristin 2026-12-17, screenshot spec):
 * a solid brand-blue rounded card above the composer, white
 * text left, a white 40dp Details pill with blue text on the
 * right, and a circled X at the top-right. Same blue-card
 * treatment as the pinned-message banner.
 */
@Composable
fun RescueFailedBanner(
    onOpenDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    BlueThreadBanner(
        text = stringResource(R.string.e2e_rescue_failed_banner),
        onDetails = onOpenDetails,
        onDismiss = onDismiss,
    )
}

/**
 * Carrier-cooldown banner (Kristin 2026-12-17): same blue
 * card as the rescue banner instead of plain text. No X:
 * cooldown is an ongoing state, so the card stays until it
 * clears; Details opens the explanation dialog.
 */
@Composable
fun CarrierCooldownBanner(onDetails: () -> Unit) {
    BlueThreadBanner(
        text = stringResource(
            R.string.carrier_cooldown_banner_automatic,
        ),
        onDetails = onDetails,
        onDismiss = null,
    )
}

@Composable
private fun BlueThreadBanner(
    text: String,
    onDetails: () -> Unit,
    onDismiss: (() -> Unit)?,
) {
    val bannerContent = onBrandBlue()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(brandBlue())
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
    ) {
        Column {
            if (onDismiss != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.End)
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(
                            R.drawable.ic_close_circle_outline,
                        ),
                        contentDescription = stringResource(
                            R.string.conversations_contacts_banner_dismiss,
                        ),
                        tint = bannerContent,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = text,
                    style = RelayText.MessageBody,
                    color = bannerContent,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                )
                Button(
                    onClick = onDetails,
                    modifier = Modifier.heightIn(min = 40.dp),
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = bannerContent,
                        contentColor = brandBlue(),
                    ),
                    contentPadding = PaddingValues(
                        horizontal = 24.dp,
                        vertical = 10.dp,
                    ),
                ) {
                    Text(
                        text = stringResource(
                            R.string.e2e_rescue_failed_open_details,
                        ),
                        style = RelayText.ButtonText,
                    )
                }
            }
        }
    }
}
