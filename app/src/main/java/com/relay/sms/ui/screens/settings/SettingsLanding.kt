/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.licensing.PLAN_TRIAL
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberEntitlement
import com.relay.sms.ui.theme.brandBlue

// ============================================================================
// Round 24 — the Settings landing. It shows ONLY the ten [SettingsSection]
// titles, in order; tapping one routes on its [SettingsDestination]. The
// sub-screen contents live in SettingsScreen.kt next to the dialogs that
// serve them; the landing is split out so that file stays under the
// TooManyFunctions threshold.
// ============================================================================

/**
 * Round 24 — one scrollable page inside the Settings Scaffold: the landing
 * or a sub-screen. Each branch gets its own scroll state, so opening a
 * sub-screen always starts at the top.
 */
@Composable
internal fun SettingsPageColumn(
    padding: PaddingValues,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState()),
    ) {
        content()
        Spacer(Modifier.size(32.dp))
    }
}

/**
 * Round 24 — the Settings landing: ONLY the ten section titles, in
 * [SettingsSection] order. Tapping one routes on its [SettingsDestination]:
 * five open a sub-screen in place, four open a screen that already exists,
 * and App language opens the system per-app language page.
 *
 * Round 74 — the landing is three groups, not one giant group
 * (Kristin confirmed, see [SettingsLandingGroups]): Group 1
 * (top) is Linked devices + Encryption, Group 2 (middle) is
 * everything else in the existing relative order, Group 3
 * (bottom) is Help, About, and Invite your friends. Each group
 * is its own [RelaySettingsGroup] in the Figma grouped style
 * (rounded 16dp rows, no blue); the 16dp gap between groups
 * rides the group padding. No row changed what it does — only
 * the grouping moved.
 *
 * Scheduled messages is deliberately NOT a row here: it moved out of
 * Settings to the main screen's 3-dot menu in feedback round 8, and it
 * stays there.
 */
@Composable
internal fun SettingsLandingContent(
    isPanicDecoy: Boolean,
    // Client mode — a linked device hides the Sending and Backup rows.
    isClientMode: Boolean = false,
    onOpenSection: (SettingsSection) -> Unit,
    // Barebones licensing — Relay Pro, above Linked devices.
    onOpenProLicense: () -> Unit = {},
    onOpenLinkedDevices: () -> Unit,
    // Round 74 — Encryption opens the existing Encryption screen
    // (AppRoot `Encryption` destination), not a sub-screen.
    onOpenEncryption: () -> Unit,
    onOpenAdvanced: () -> Unit,
    onOpenHelp: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLanguage: () -> Unit,
    // Round 36 — "Invite your friends" at the bottom of the
    // landing: the same share sheet as the conversation-list
    // menu's "Invite friends".
    onInviteFriends: () -> Unit,
) {
    val sdkInt = android.os.Build.VERSION.SDK_INT
    val entitlement = rememberEntitlement()
    // Kristin 2026-12-17 — until a license is activated, the top
    // Relay Pro row alone is brand blue so it stands out; Linked
    // devices and Encryption below it stay normal. Free and trial
    // (not paid) are blue; an activated license turns the blue off.
    val highlightProRow = !entitlement.hasActivatedLicense
    val proRowColor = brandBlue()
    val onTap: (SettingsSection) -> Unit = { section ->
        when (section.destination) {
            SettingsDestination.SUB_SCREEN -> onOpenSection(section)
            SettingsDestination.PRO_LICENSE -> onOpenProLicense()
            SettingsDestination.LINKED_DEVICES -> onOpenLinkedDevices()
            SettingsDestination.ENCRYPTION -> onOpenEncryption()
            SettingsDestination.SYSTEM_LANGUAGE -> onOpenLanguage()
            SettingsDestination.ADVANCED -> onOpenAdvanced()
            SettingsDestination.HELP -> onOpenHelp()
            SettingsDestination.ABOUT -> onOpenAbout()
        }
    }
    // Round 74 — the three groups, top to bottom. A group with
    // no visible row renders nothing, not an empty card (in
    // practice Group 1 always has a row: Linked devices hides
    // only in a decoy, Encryption only on a client — never both
    // at once — and Group 3 always has Help, About, and Invite).
    for (group in SettingsLandingGroups.GROUP_ORDER) {
        val sections = SettingsLandingGroups.sectionsFor(group).filter { section ->
            SettingsSectionMapping.isVisible(section, isPanicDecoy, sdkInt, isClientMode)
        }
        val isLastGroup = group == SettingsLandingGroups.GROUP_ORDER.last()
        if (sections.isEmpty() && !isLastGroup) continue
        RelaySettingsGroup(
            modifier = Modifier.padding(bottom = 16.dp),
        ) {
            for (section in sections) {
                val highlighted = section == SettingsSection.PRO_LICENSE && highlightProRow
                item(
                    onClick = { onTap(section) },
                    containerColor = if (highlighted) proRowColor else null,
                ) {
                    // Barebones licensing — Linked devices is Pro: dimmed
                    // with the PRO pill for free users. The tap still
                    // opens the screen (an already-linked device must
                    // stay manageable / disconnectable); enabling the
                    // server or pairing explains Pro there.
                    val gatedRow = section == SettingsSection.LINKED_DEVICES &&
                        !entitlement.pro
                    RelaySettingRow(
                        icon = landingIcon(section),
                        title = stringResource(section.titleRes),
                        subtitle = if (section == SettingsSection.PRO_LICENSE) {
                            stringResource(
                                when {
                                    entitlement.onTrial ||
                                        entitlement.plan == PLAN_TRIAL ->
                                        R.string.pro_row_subtitle_trial
                                    entitlement.pro ->
                                        R.string.pro_row_subtitle_active
                                    else -> R.string.pro_row_subtitle_free
                                },
                            )
                        } else {
                            null
                        },
                        highlighted = highlighted,
                        chevron = true,
                        modifier = Modifier.proDim(!gatedRow),
                        trailing = if (gatedRow) {
                            { ProPill() }
                        } else {
                            null
                        },
                    )
                }
            }
            if (isLastGroup) {
                // Round 36 — "Invite your friends", the last row
                // of the landing (Group 3). No chevron: it opens
                // the share sheet, not a screen. Visible in every
                // mode (a public share).
                item(onClick = onInviteFriends) {
                    RelaySettingRow(
                        icon = Icons.Outlined.PersonAdd,
                        title = stringResource(R.string.invite_friends_settings),
                    )
                }
            }
        }
    }
}

/**
 * Round 24 — the landing icon for a section: the icon its old card used,
 * where it had one (Devices, Palette, Notifications, Security, Backup,
 * Language, Tune, Help, Info); Sending takes the Send icon, since its
 * card had no single icon.
 */
private fun landingIcon(section: SettingsSection): ImageVector = when (section) {
    SettingsSection.PRO_LICENSE -> Icons.Outlined.WorkspacePremium
    SettingsSection.LINKED_DEVICES -> Icons.Outlined.Devices
    SettingsSection.ENCRYPTION -> Icons.Outlined.Lock
    SettingsSection.APPEARANCE -> Icons.Outlined.Palette
    SettingsSection.SENDING -> Icons.Outlined.Send
    SettingsSection.NOTIFICATIONS -> Icons.Outlined.Notifications
    SettingsSection.SECURITY_PRIVACY -> Icons.Outlined.Security
    SettingsSection.BACKUP -> Icons.Outlined.Backup
    SettingsSection.APP_LANGUAGE -> Icons.Outlined.Language
    SettingsSection.ADVANCED -> Icons.Outlined.Tune
    SettingsSection.HELP -> Icons.Outlined.HelpOutline
    SettingsSection.ABOUT -> Icons.Outlined.Info
}
