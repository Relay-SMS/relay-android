/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.brandBlue

/**
 * Which destinations the bottom menu renders, in order.
 *
 * Round 72 made it all three at all times (the round-64/71
 * content gates were the two bugs: tapping Vault dropped
 * Scheduled from the menu; tapping Scheduled hid the menu
 * entirely). Kristin 2026-12-13: Vault and Scheduled are now
 * OPT-IN tabs, hidden by default, each enabled by its own
 * Settings → Appearance toggle (one switch for both, synced
 * display setting) — see [vaultScheduledTabVisibility] for
 * how content and entitlement decide the rest.
 *
 * [selected] always renders, even when its toggle is off: the
 * Vault/Scheduled screens stay reachable without their tab
 * (move-to-Vault, a scheduled-send confirmation), and the bar
 * there is the way back to Messages — a bar that dropped the
 * current tab would strand the user. On Messages with both
 * toggles off this is just [BottomMenuDestination.MESSAGES]
 * and [RelayBottomMenu] renders no bar at all. Pure (no
 * Compose) so the rule is unit-testable without a Compose host.
 */
/**
 * Kristin 2026-12-13 — which of Vault / Scheduled show.
 * [showWhenEmpty] (the one Appearance toggle) shows both
 * always. Otherwise content decides: Pro shows each tab
 * only while it has content; Free shows BOTH as soon as
 * either has content — scheduling a message on Free leaves
 * the Vault tab (with its PRO pill) in view as the upgrade
 * push. Pure so the rule is unit-testable.
 */
internal fun vaultScheduledTabVisibility(
    showWhenEmpty: Boolean,
    vaultHasContent: Boolean,
    scheduledHasContent: Boolean,
    isPro: Boolean,
): Pair<Boolean, Boolean> = when {
    showWhenEmpty -> true to true
    isPro -> vaultHasContent to scheduledHasContent
    vaultHasContent || scheduledHasContent -> true to true
    else -> false to false
}

internal fun bottomMenuDestinations(
    showVaultTab: Boolean,
    showScheduledTab: Boolean,
    selected: BottomMenuDestination = BottomMenuDestination.MESSAGES,
): List<BottomMenuDestination> = buildList {
    add(BottomMenuDestination.MESSAGES)
    if (showVaultTab || selected == BottomMenuDestination.VAULT) {
        add(BottomMenuDestination.VAULT)
    }
    if (showScheduledTab || selected == BottomMenuDestination.SCHEDULED) {
        add(BottomMenuDestination.SCHEDULED)
    }
}

/**
 * Round 72 — whether a top-level screen shows the bottom menu at
 * all. Pure (no Compose) so the rule is unit-testable: the menu
 * shows on every top-level screen — never in the archived list,
 * and never in a panic-decoy session (the whole menu is suppressed
 * there, Vault item included, so the feature stays undiscoverable).
 * Content never gates it: an empty Vault or an empty Scheduled
 * list still shows its tab while that tab is enabled. (With both
 * opt-in tabs off, [RelayBottomMenu] itself renders no bar on
 * Messages — see [bottomMenuDestinations].)
 */
internal fun bottomMenuVisible(
    archived: Boolean,
    isPanicDecoy: Boolean,
): Boolean = !archived && !isPanicDecoy

/**
 * Round 72 — what a bottom-menu tap does on a top-level screen.
 * Pure (no Compose) so the navigation mapping is unit-testable.
 * Every destination navigates now: Messages goes back to the
 * conversation list, Vault and Scheduled to their screens. (Round
 * 71 made Messages a no-op — the menu only lived on the list, so
 * there was nowhere to go. The menu now lives on all three tabs,
 * so Messages must navigate from Vault and Scheduled.)
 */
internal fun bottomMenuSelectAction(
    destination: BottomMenuDestination,
    onOpenMessages: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenScheduledMessages: () -> Unit,
) {
    when (destination) {
        BottomMenuDestination.MESSAGES -> onOpenMessages()
        BottomMenuDestination.VAULT -> onOpenVault()
        BottomMenuDestination.SCHEDULED -> onOpenScheduledMessages()
    }
}

/**
 * Round 72 — the bottom menu's colours, in one place.
 *
 * Light mode is unchanged (the active tab stays brand blue
 * #1E4FD8, the pill the scheme `primaryContainer`).
 *
 * Dark mode follows Kristin's call (2026-11-30, the Signal
 * pattern): the icons and labels keep the EXACT same colour
 * active or not ([onSurface]) — no colour change on the icon —
 * and only the indicator marks the active tab: a rounded pill of
 * grey LIGHTER than the bar, behind the icon. The bar is dark (and
 * true black under AMOLED), so the pill is the surface lightened
 * toward white by [DARK_INDICATOR_LIGHTEN] — solid grey, visible
 * on black and on dark-navy surfaces alike, dark enough that the
 * light icon on it still reads (~13:1 on black).
 */
internal data class BottomMenuColors(
    val selectedIcon: Color,
    val unselectedIcon: Color,
    val selectedText: Color,
    val unselectedText: Color,
    val indicator: Color,
)

/** Round 72 — how far the dark-mode active pill lightens from the bar surface toward white. */
internal const val DARK_INDICATOR_LIGHTEN = 0.22f

/**
 * Round 72 — the menu colours for a theme. Pure (no Compose) so
 * the rules are unit-testable: light mode keeps the blue active
 * tab, dark mode keeps one icon/label colour and marks the active
 * tab with the lighter-grey pill only.
 */
internal fun bottomMenuColors(
    isDark: Boolean,
    surface: Color,
    onSurface: Color,
    onSurfaceVariant: Color,
    primaryContainer: Color,
    brandBlue: Color,
): BottomMenuColors {
    return if (isDark) {
        BottomMenuColors(
            selectedIcon = onSurface,
            unselectedIcon = onSurface,
            selectedText = onSurface,
            unselectedText = onSurface,
            indicator = lerp(surface, Color.White, DARK_INDICATOR_LIGHTEN),
        )
    } else {
        BottomMenuColors(
            // Light dynamic colours can give a dark active
            // circle; a dark icon on it is unreadable (Kristin)
            // — white there, brand blue on a light pill.
            selectedIcon = if (primaryContainer.luminance() < 0.5f) {
                Color.White
            } else {
                brandBlue
            },
            unselectedIcon = onSurfaceVariant,
            selectedText = brandBlue,
            unselectedText = onSurfaceVariant,
            indicator = primaryContainer,
        )
    }
}

/**
 * Round 64 — the bottom menu: a standard Material 3 [NavigationBar],
 * full-width — Messages (left), Vault, Scheduled (right). The style
 * follows the Tempo app's bottom menu (two items, pill indicator on
 * the active one) as seen in its README screenshots ONLY — this is
 * Relay's own implementation in Relay's theme colours (brand blue
 * indicator, never Tempo's purple), no Tempo code was read or copied.
 *
 * Round 72 — the menu is a tab bar now: tapping a destination
 * switches tabs instead of pushing a screen. Kristin
 * 2026-12-13 — Vault/Scheduled visibility is computed by
 * [vaultScheduledTabVisibility] (one show-when-empty toggle;
 * non-empty auto-shows) and arrives here as [showVaultTab] /
 * [showScheduledTab]; the selected tab always renders as the
 * way back (see [bottomMenuDestinations]). With neither
 * showing on Messages there is no bar at all — a lone
 * Messages tab would be clutter.
 *
 * The destinations live in [BottomMenuDestination] (own file).
 *
 * Dark mode (round 72, Kristin 2026-11-30, Signal pattern): the
 * active tab is marked by a lighter-grey pill behind the icon
 * only — the icons keep the same colour active or not (see
 * [bottomMenuColors]). Light mode is unchanged (blue active, which
 * Kristin likes). The bar darkness is read off the scheme itself
 * (surface luminance), so this follows the app's theme mode
 * (System/Light/Dark), dynamic colours, and AMOLED true black —
 * not just the system setting.
 */
@Composable
fun RelayBottomMenu(
    selected: BottomMenuDestination,
    onSelect: (BottomMenuDestination) -> Unit,
    modifier: Modifier = Modifier,
    showVaultTab: Boolean = false,
    showScheduledTab: Boolean = false,
) {
    val destinations = bottomMenuDestinations(showVaultTab, showScheduledTab, selected)
    // Neither extra tab showing (and not standing on one):
    // no bar, rather than a bar holding only Messages.
    if (destinations.size < 2) return
    val cs = MaterialTheme.colorScheme
    val isDark = cs.surface.luminance() < 0.5f
    val colors = bottomMenuColors(
        isDark = isDark,
        surface = cs.surface,
        onSurface = cs.onSurface,
        onSurfaceVariant = cs.onSurfaceVariant,
        primaryContainer = cs.primaryContainer,
        brandBlue = brandBlue(),
    )
    NavigationBar(
        modifier = modifier,
        containerColor = cs.surface,
        contentColor = cs.onSurface,
    ) {
        for (destination in destinations) {
            BottomMenuItem(
                destination = destination,
                selected = selected == destination,
                onSelect = onSelect,
                colors = colors,
            )
        }
    }
}

/**
 * Round 71 — one item of the bottom menu, extracted so the three
 * destinations share the item code (icon + label + colours) instead
 * of triplicating the [NavigationBarItem] block. Scheduled reuses
 * the `ic_schedule` drawable the overflow menu used to carry.
 *
 * Round 72 — the colours arrive as one [BottomMenuColors]: the
 * dark-mode rule (same icon colour active or not, pill only) lives
 * in [bottomMenuColors], not in this item.
 */
@Composable
private fun RowScope.BottomMenuItem(
    destination: BottomMenuDestination,
    selected: Boolean,
    onSelect: (BottomMenuDestination) -> Unit,
    colors: BottomMenuColors,
) {
    val label = when (destination) {
        BottomMenuDestination.MESSAGES -> stringResource(R.string.bottom_menu_messages)
        BottomMenuDestination.VAULT -> stringResource(R.string.tab_vault)
        BottomMenuDestination.SCHEDULED -> stringResource(R.string.bottom_menu_scheduled)
    }
    // Barebones licensing — Vault is Pro: its tab dims to 50% with
    // the PRO pill for free users. The tap still switches tabs (an
    // already-populated Vault stays viewable); the Vault screen
    // explains Pro when it is empty, and moving items in is gated.
    val vaultGated = destination == BottomMenuDestination.VAULT && !rememberIsPro()
    NavigationBarItem(
        selected = selected,
        onClick = { onSelect(destination) },
        modifier = Modifier.proDim(!vaultGated),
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
            Row {
                Text(
                    text = label,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (vaultGated) {
                    ProPill(modifier = Modifier.padding(start = 4.dp))
                }
            }
        },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = colors.selectedIcon,
            unselectedIconColor = colors.unselectedIcon,
            selectedTextColor = colors.selectedText,
            unselectedTextColor = colors.unselectedText,
            indicatorColor = colors.indicator,
        ),
    )
}
