/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.relay.sms.R
import com.relay.sms.ui.theme.brandBlue

/**
 * Round 71 — which destinations the bottom menu renders, in order:
 * Messages always, Vault only while the Vault has content, Scheduled
 * only while a scheduled message exists. Pure (no Compose) so the
 * visibility rules are unit-testable without a Compose host.
 */
internal fun bottomMenuDestinations(
    vaultHasContent: Boolean,
    hasScheduledMessages: Boolean,
): List<BottomMenuDestination> {
    val destinations = mutableListOf(BottomMenuDestination.MESSAGES)
    if (vaultHasContent) destinations += BottomMenuDestination.VAULT
    if (hasScheduledMessages) destinations += BottomMenuDestination.SCHEDULED
    return destinations
}

/**
 * Round 71 — whether the conversation list shows the bottom menu at
 * all. Pure (no Compose) so the rule is unit-testable: the menu
 * shows when EITHER the Vault or Scheduled has content — either
 * alone is enough — never in the archived list, and never in a
 * panic-decoy session (the whole menu is suppressed there, Vault
 * item included, so the feature stays undiscoverable).
 */
internal fun bottomMenuVisible(
    archived: Boolean,
    vaultHasContent: Boolean,
    hasScheduledMessages: Boolean,
    isPanicDecoy: Boolean,
): Boolean = !archived && (vaultHasContent || hasScheduledMessages) && !isPanicDecoy

/**
 * Round 71 — what a bottom-menu tap does on the conversation list.
 * Pure (no Compose) so the navigation mapping is unit-testable.
 * Vault and Scheduled open their screens; Messages is a no-op
 * (already here — the menu only lives on the list, so there is no
 * persistent "Scheduled selected" state to maintain).
 */
internal fun bottomMenuSelectAction(
    destination: BottomMenuDestination,
    onOpenVault: () -> Unit,
    onOpenScheduledMessages: () -> Unit,
) {
    when (destination) {
        BottomMenuDestination.VAULT -> onOpenVault()
        BottomMenuDestination.SCHEDULED -> onOpenScheduledMessages()
        BottomMenuDestination.MESSAGES -> Unit
    }
}

/**
 * Round 64 — the bottom menu: a standard Material 3 [NavigationBar],
 * full-width — Messages (left) and Vault (right), plus Scheduled
 * (round 71, rightmost, only while a scheduled message exists). The
 * style follows the Tempo app's bottom menu (two items, pill
 * indicator on the active one) as seen in its README screenshots
 * ONLY — this is Relay's own implementation in Relay's theme
 * colours (brand blue indicator, never Tempo's purple), no Tempo
 * code was read or copied.
 *
 * The bar shows only when the Vault or Scheduled has content (its
 * visibility is the caller's job — see [bottomMenuVisible]). It is
 * suppressed in a panic-decoy session entirely — a Vault item would
 * reveal the feature exists. The Messages item uses the outlined
 * chat-bubble icon; the Vault item reuses the lock icon the overflow
 * menu used to carry.
 *
 * The destinations live in [BottomMenuDestination] (own file).
 *
 * Round 71 — dark mode: the active tab is light gray, not blue.
 * In dark mode the bar (surface) is dark, so the light-mode
 * treatment — dark-blue pill (`primaryContainer` #004788) + blue
 * icon/text — is hard to read. The bar darkness is read off the
 * scheme itself (surface luminance), so this follows the app's
 * theme mode (System/Light/Dark), dynamic colours, and AMOLED
 * true black — not just the system setting. Light mode is
 * unchanged (blue active, which Kristin likes).
 *
 * Round 71 — a third item, Scheduled (rightmost), joins the menu:
 * "Scheduled messages" moved out of the conversation-list overflow
 * menu here. It renders only while a scheduled message exists
 * ([hasScheduledMessages]); the Vault item likewise renders only
 * while [vaultHasContent]. Both default to the round-64 behaviour
 * (Vault shown, Scheduled hidden) so the Vault screen's call site
 * — which guards on its own non-empty rows — stays unchanged.
 */
@Composable
fun RelayBottomMenu(
    selected: BottomMenuDestination,
    onSelect: (BottomMenuDestination) -> Unit,
    modifier: Modifier = Modifier,
    vaultHasContent: Boolean = true,
    hasScheduledMessages: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.luminance() < 0.5f
    // No neutral light gray exists in the theme (the pale scheme
    // colours are blue-tinted, which is what dark mode must avoid),
    // so the pill is a fixed light gray #D3D3D3. Dark icon on it is
    // ~11.5:1, white label on the dark bar ~17:1.
    val selectedIconColor = if (isDark) cs.surface else brandBlue()
    val selectedTextColor = if (isDark) cs.onSurface else brandBlue()
    val indicatorColor = if (isDark) Color(0xFFD3D3D3) else cs.primaryContainer
    NavigationBar(
        modifier = modifier,
        containerColor = cs.surface,
        contentColor = cs.onSurface,
    ) {
        for (destination in bottomMenuDestinations(vaultHasContent, hasScheduledMessages)) {
            BottomMenuItem(
                destination = destination,
                selected = selected == destination,
                onSelect = onSelect,
                selectedIconColor = selectedIconColor,
                selectedTextColor = selectedTextColor,
                indicatorColor = indicatorColor,
            )
        }
    }
}

/**
 * Round 71 — one item of the bottom menu, extracted so the three
 * destinations share the item code (icon + label + colours) instead
 * of triplicating the [NavigationBarItem] block. Scheduled reuses
 * the `ic_schedule` drawable the overflow menu used to carry.
 */
@Composable
private fun RowScope.BottomMenuItem(
    destination: BottomMenuDestination,
    selected: Boolean,
    onSelect: (BottomMenuDestination) -> Unit,
    selectedIconColor: Color,
    selectedTextColor: Color,
    indicatorColor: Color,
) {
    val label = when (destination) {
        BottomMenuDestination.MESSAGES -> stringResource(R.string.bottom_menu_messages)
        BottomMenuDestination.VAULT -> stringResource(R.string.tab_vault)
        BottomMenuDestination.SCHEDULED -> stringResource(R.string.bottom_menu_scheduled)
    }
    NavigationBarItem(
        selected = selected,
        onClick = { onSelect(destination) },
        icon = {
            if (destination == BottomMenuDestination.SCHEDULED) {
                Icon(
                    painter = painterResource(R.drawable.ic_schedule),
                    contentDescription = null,
                )
            } else {
                Icon(
                    imageVector = when (destination) {
                        BottomMenuDestination.MESSAGES -> Icons.Outlined.ChatBubbleOutline
                        else -> Icons.Outlined.Lock
                    },
                    contentDescription = null,
                )
            }
        },
        label = {
            Text(
                text = label,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = selectedIconColor,
            selectedTextColor = selectedTextColor,
            indicatorColor = indicatorColor,
        ),
    )
}
