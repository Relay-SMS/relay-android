/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.relay.sms.R
import com.relay.sms.ui.theme.brandBlue

/**
 * Round 64 — the bottom menu: a standard Material 3 [NavigationBar],
 * full-width, two items — Messages (left) and Vault (right). The
 * style follows the Tempo app's bottom menu (two items, pill
 * indicator on the active one) as seen in its README screenshots
 * ONLY — this is Relay's own implementation in Relay's theme
 * colours (brand blue indicator, never Tempo's purple), no Tempo
 * code was read or copied.
 *
 * The bar shows only when the Vault has content (its visibility is
 * the caller's job: `vaultHasContent && !isPanicDecoy`). It is
 * suppressed in a panic-decoy session entirely — a Vault item would
 * reveal the feature exists. The Messages item uses the outlined
 * chat-bubble icon; the Vault item reuses the lock icon the overflow
 * menu used to carry.
 *
 * The destinations live in [BottomMenuDestination] (own file).
 */
@Composable
fun RelayBottomMenu(
    selected: BottomMenuDestination,
    onSelect: (BottomMenuDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    NavigationBar(
        modifier = modifier,
        containerColor = cs.surface,
        contentColor = cs.onSurface,
    ) {
        NavigationBarItem(
            selected = selected == BottomMenuDestination.MESSAGES,
            onClick = { onSelect(BottomMenuDestination.MESSAGES) },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.ChatBubbleOutline,
                    contentDescription = null,
                )
            },
            label = {
                Text(
                    text = stringResource(R.string.bottom_menu_messages),
                    fontWeight = if (selected == BottomMenuDestination.MESSAGES) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    },
                )
            },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = brandBlue(),
                selectedTextColor = brandBlue(),
                indicatorColor = cs.primaryContainer,
            ),
        )
        NavigationBarItem(
            selected = selected == BottomMenuDestination.VAULT,
            onClick = { onSelect(BottomMenuDestination.VAULT) },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                )
            },
            label = {
                Text(
                    text = stringResource(R.string.tab_vault),
                    fontWeight = if (selected == BottomMenuDestination.VAULT) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    },
                )
            },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = brandBlue(),
                selectedTextColor = brandBlue(),
                indicatorColor = cs.primaryContainer,
            ),
        )
    }
}
