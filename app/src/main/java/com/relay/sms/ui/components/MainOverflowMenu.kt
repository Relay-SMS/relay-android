/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.settings.SortMode
import com.relay.sms.invite.InviteFriends
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.launch

/**
 * The main screen's 3-dot button + overflow menu, shared by the
 * conversation list search pill and the Vault / Scheduled search
 * pills (Kristin 2026-12-02: same menu on the right side of those
 * search bars, just like the main screen). The button is the same
 * 36dp circle with the tall ⋮; [offsetX] is the pill's 9dp shift
 * toward the edge (0 in a title bar). Mark-all-read keeps its
 * confirmation dialog; create-contact and invite behave exactly as
 * on the main screen.
 */
@Composable
fun MainOverflowMenuButton(
    sortMode: SortMode,
    isClientMode: Boolean,
    archived: Boolean,
    snackbarHost: SnackbarHostState,
    onMarkAllRead: () -> Unit,
    onNewGroup: () -> Unit,
    onNewNote: () -> Unit,
    onOpenArchived: () -> Unit,
    onOpenSettings: () -> Unit,
    onSortModeChange: (SortMode) -> Unit,
    offsetX: Dp = 9.dp,
) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val inviteChooserTitle = stringResource(R.string.invite_friends)
    val noContactsMessage = stringResource(R.string.phone_action_no_contacts)
    var overflowOpen by remember { mutableStateOf(false) }
    var showMarkAllReadConfirm by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier.size(36.dp).offset(x = offsetX),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .clickable(onClick = { overflowOpen = true })
                .semantics { role = Role.Button },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert_tall),
                contentDescription = stringResource(R.string.action_more),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        MainOverflowMenu(
            expanded = overflowOpen,
            onDismiss = { overflowOpen = false },
            archived = archived,
            isClientMode = isClientMode,
            sortMode = sortMode,
            onMarkAllRead = { showMarkAllReadConfirm = true },
            onCreateContact = {
                if (!ContactIntents.createContact(ctx)) {
                    scope.launch {
                        snackbarHost.showError(
                            noContactsMessage,
                        )
                    }
                }
            },
            onNewGroup = onNewGroup,
            onNewNote = onNewNote,
            onOpenArchived = onOpenArchived,
            onOpenSettings = onOpenSettings,
            onInviteFriends = { InviteFriends.share(ctx, inviteChooserTitle) },
            onSortModeChange = onSortModeChange,
        )
    }
    MarkAllReadConfirmDialog(
        visible = showMarkAllReadConfirm,
        onDismiss = { showMarkAllReadConfirm = false },
        onConfirm = {
            onMarkAllRead()
            showMarkAllReadConfirm = false
        },
    )
}

/**
 * Feedback round 10 — the home overflow menu, extracted from the old top bar so
 * the new search-pill header can anchor it to the ⋮ inside the pill. Same items,
 * same behaviour — just reached from the menu in the pill instead of the title
 * bar. The 3-dot button and this menu live in the same anchor Box, so the menu
 * opens below-right, under the ⋮.
 */
@Composable
fun MainOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    archived: Boolean,
    isClientMode: Boolean = false,
    sortMode: SortMode,
    onMarkAllRead: () -> Unit,
    onCreateContact: () -> Unit,
    onNewGroup: () -> Unit,
    onNewNote: () -> Unit,
    onOpenArchived: () -> Unit,
    onOpenSettings: () -> Unit,
    onInviteFriends: () -> Unit,
    onSortModeChange: (SortMode) -> Unit,
) {
    // Round 4 — rounded menu like the rest of the refreshed UI: 18dp, the same
    // radius as the bubble long-press menu (BubbleMenuTrigger) and the theme's
    // large shape.
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        // Feedback round 6 — 10dp more breathing room on each side than the
        // Material default, like the bubble menu and the thread overflow menu.
        modifier = Modifier.padding(horizontal = 10.dp),
    ) {
        // v1.8.0 — action "Tout marquer comme lu". Utile quand l'user a lu ses
        // messages dans une autre app SMS et que les badges Relay persistent
        // (cache `messages.read` désynchronisé du système).
        // Client mode C3 — wired: the `mark_all_read` frame clears the
        // hub's unread too.
        DropdownMenuItem(
            leadingIcon = {
                Icon(painterResource(R.drawable.ic_checkmark), null, Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.action_mark_all_read)) },
            onClick = {
                onDismiss()
                onMarkAllRead()
            },
        )
        // Ouvre l'éditeur de contacts du système sur un formulaire vierge
        // (aucun numéro de contexte à ce niveau). Feedback snackbar si aucune
        // app Contacts n'est installée. Partage le helper ContactIntents avec
        // l'écran de composition.
        // Client mode C3 — contact creation stays hidden on a linked
        // device (no contact frames until C4).
        if (!isClientMode) {
            DropdownMenuItem(
                leadingIcon = {
                    // 20dp, not 24dp: this glyph's 15-unit viewport fills
                    // more of its box than the others, so at 24dp it read
                    // larger than every other menu icon (Kristin
                    // 2026-12-02). 20dp matches their visual size.
                    Icon(painterResource(R.drawable.ic_add_contact), null, Modifier.size(20.dp))
                },
                text = { Text(stringResource(R.string.action_create_contact)) },
                onClick = {
                    onDismiss()
                    onCreateContact()
                },
            )
        }
        // v1.28.3 — créer un groupe ouvre le composeur en mode groupe : toucher
        // un contact y ajoute une puce au lieu d'ouvrir le fil.
        // Client mode C3 — wired: the compose flow sends
        // `create_conversation`.
        DropdownMenuItem(
            leadingIcon = {
                Icon(painterResource(R.drawable.ic_new_group), null, Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.action_new_group)) },
            onClick = {
                onDismiss()
                onNewGroup()
            },
        )
        // Morning bundle — "New note" directly under "New group"
        // (Kristin 2026-12-02), opening the existing naming step.
        // Visible in client mode too, like the compose screen's
        // row: creation rides the `create_note` frame there.
        DropdownMenuItem(
            leadingIcon = {
                Icon(painterResource(R.drawable.ic_note), null, Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.action_new_note)) },
            onClick = {
                onDismiss()
                onNewNote()
            },
        )
        // Archived chats used to live as an icon on the top bar; it now
        // lives here, so the bar stays a title plus the overflow. Same
        // destination, same behaviour — just reached from the menu.
        // Round 64 — the Vault left this menu: it now lives in the
        // bottom menu (Messages / Vault), which shows only when the
        // Vault has content. The panic-decoy hiding that used to live
        // here moved with it (the whole menu is suppressed in decoy).
        // Round 71 — Scheduled left this menu too: it is now the
        // "Scheduled" item of the bottom menu, shown only while a
        // scheduled message exists. (Client mode C3 — schedules still
        // go via the `schedule_message` frame, and the scheduler is
        // gated so local rows never fire on a linked device; only
        // this entry point moved.)
        if (!archived) {
            DropdownMenuItem(
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_archive_outline), null, Modifier.size(24.dp))
                },
                text = { Text(stringResource(R.string.tab_archived)) },
                onClick = {
                    onDismiss()
                    onOpenArchived()
                },
            )
        }
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Outlined.Settings, null, Modifier.size(24.dp)) },
            text = { Text(stringResource(R.string.settings_title)) },
            onClick = {
                onDismiss()
                onOpenSettings()
            },
        )
        // Round 36 — "Invite friends", right below Settings:
        // opens the Android share sheet with the invite text.
        // Visible in every mode (a public share, nothing to hide).
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Outlined.PersonAdd, null, Modifier.size(24.dp)) },
            text = { Text(stringResource(R.string.invite_friends)) },
            onClick = {
                onDismiss()
                onInviteFriends()
            },
        )
        // Sort section. Header is a non-interactive label rendered with
        // `enabled = false` so the user can read it without it looking like
        // an action item. The 3 sort options follow with a trailing check on
        // the active mode.
        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
        )
        DropdownMenuItem(
            text = {
                Text(
                    stringResource(R.string.sort_section),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            onClick = { },
            enabled = false,
        )
        SortMenuItem(
            label = stringResource(R.string.sort_date),
            selected = sortMode == SortMode.DATE,
            onClick = {
                onDismiss()
                onSortModeChange(SortMode.DATE)
            },
        )
        SortMenuItem(
            label = stringResource(R.string.sort_unread),
            selected = sortMode == SortMode.UNREAD_FIRST,
            onClick = {
                onDismiss()
                onSortModeChange(SortMode.UNREAD_FIRST)
            },
        )
    }
}

/**
 * Sort-picker entry inside the overflow menu. Renders a leading check mark on the currently
 * active mode so the user sees the current state at a glance — no separate dialog, no extra tap.
 */
@Composable
private fun SortMenuItem(label: String, selected: Boolean, onClick: () -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // v1.2.3 audit U22: Semantics expose the radio-button role + selected state so TalkBack
    // reads "Date, sélectionné" instead of just "Date". U14: short haptic when the user
    // changes the sort mode (Material guideline for state-change feedback).
    DropdownMenuItem(
        leadingIcon = {
            if (selected) {
                Icon(painterResource(R.drawable.ic_checkmark), null, Modifier.size(24.dp))
            } else {
                Spacer(Modifier.size(24.dp))
            }
        },
        text = { Text(label) },
        onClick = {
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
            onClick()
        },
        modifier = Modifier.semantics {
            this.selected = selected
            role = Role.RadioButton
            contentDescription = label
        },
    )
}

/**
 * v1.8.0 — the "Tout marquer comme lu" confirmation dialog. Action
 * non destructive, dialog simple (pas d'autofocus complexe — c'est
 * de l'UX, pas une action irreversible).
 *
 * Extracted from [ConversationsScreen] to keep it under the Detekt
 * complexity ceiling.
 */
@Composable
fun MarkAllReadConfirmDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (visible) {
        RelayDialog(
            onDismissRequest = onDismiss,
            title = stringResource(R.string.action_mark_all_read),
            content = {
                Text(
                    text = stringResource(R.string.mark_all_read_confirm_body),
                    style = RelayText.MessageBody,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_confirm),
                    onClick = onConfirm,
                    confirm = true,
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = onDismiss,
                )
            },
        )
    }
}
