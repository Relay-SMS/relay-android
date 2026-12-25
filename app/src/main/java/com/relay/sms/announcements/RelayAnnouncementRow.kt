/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Label
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.screens.conversations.categoryLabel
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.BrandBlue
import com.relay.sms.ui.theme.BrandDanger
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.LocalMessageTextFactor
import com.relay.sms.ui.theme.MessageTextSize
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.blockedTextColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.scaledBy
import com.relay.sms.ui.util.relativeRowLabel
import com.relay.sms.ui.util.rememberChatFormatters

/**
 * The Relay avatar: the white logo mark on the fixed brand-blue disc
 * (Kristin 2026-12-25: blue here with the white icon, not the
 * launcher's white background with blue logo — and fixed blue, so
 * dynamic colours cannot wash the disc out from under the white
 * mark). This is a system conversation, not a contact, so it never
 * shows initials or a photo.
 */
@Composable
internal fun RelayAnnouncementAvatar(
    size: androidx.compose.ui.unit.Dp = 48.dp,
    markScale: Float = 1.5f,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(BrandBlue),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_relay_mark_white),
            contentDescription = null,
            modifier = Modifier
                .fillMaxSize()
                .scale(markScale),
        )
    }
}

/**
 * The Relay Official list row: the conversation-row layout (72dp,
 * 16dp inset, 48dp avatar, 17dp avatar-text gap, name over preview,
 * relative date right, unread pill) named "Relay Official",
 * previewing the newest announcement's title, with the mute icon
 * next to the name while muted — the normal-conversation row.
 *
 * Gestures mirror a normal conversation / the note row: swipe right
 * asks to delete (never a silent delete; deleted announcements do
 * not come back), swipe left opens the thread, long-press opens
 * the actions sheet (Mute/Unmute, Categories, Delete).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayAnnouncementRow(
    summary: RelayAnnouncementsSummary,
    showAvatars: Boolean,
    previewLines: Int,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onSetMuted: (Boolean) -> Unit = {},
    customCategories: List<CustomCategory> = emptyList(),
    onSetCategory: (MessageCategory?, Long?) -> Unit = { _, _ -> },
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var pendingDelete by remember { mutableStateOf(false) }
    var actionsSheetOpen by remember { mutableStateOf(false) }
    var categorySheetOpen by remember { mutableStateOf(false) }
    var swipeOpenConsumed by remember { mutableStateOf(false) }
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { target ->
            when (target) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    pendingDelete = true
                    false
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    if (!swipeOpenConsumed) {
                        swipeOpenConsumed = true
                        onOpen()
                    }
                    false
                }
                SwipeToDismissBoxValue.Settled -> false
            }
        },
        positionalThreshold = { distance -> distance * 0.35f },
    )
    LaunchedEffect(dismissState.targetValue) {
        if (dismissState.targetValue == SwipeToDismissBoxValue.Settled) {
            swipeOpenConsumed = false
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            val trashPainter = painterResource(R.drawable.ic_trash)
            val openPainter = rememberVectorPainter(Icons.AutoMirrored.Outlined.ArrowForward)
            val dir = dismissState.dismissDirection
            val (bg, icon, align) = when (dir) {
                SwipeToDismissBoxValue.StartToEnd ->
                    Triple(BrandDanger, trashPainter, Alignment.CenterStart)
                SwipeToDismissBoxValue.EndToStart ->
                    Triple(cs.primary, openPainter, Alignment.CenterEnd)
                else -> Triple(cs.surface, trashPainter, Alignment.Center)
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .padding(horizontal = 24.dp),
                contentAlignment = align,
            ) {
                if (dir != SwipeToDismissBoxValue.Settled) {
                    Icon(
                        painter = icon,
                        contentDescription = null,
                        tint = onBrandBlue(),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        },
    ) {
        RelayAnnouncementRowContent(
            summary = summary,
            showAvatars = showAvatars,
            previewLines = previewLines,
            onOpen = onOpen,
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                actionsSheetOpen = true
            },
        )
    }

    if (actionsSheetOpen) {
        RelayAnnouncementActionsSheet(
            summary = summary,
            onDismiss = { actionsSheetOpen = false },
            onToggleMute = {
                actionsSheetOpen = false
                onSetMuted(!summary.muted)
            },
            onMoveToCategory = {
                actionsSheetOpen = false
                categorySheetOpen = true
            },
            onDeleteRequested = {
                actionsSheetOpen = false
                pendingDelete = true
            },
        )
    }

    if (categorySheetOpen) {
        RelayAnnouncementCategorySheet(
            summary = summary,
            customCategories = customCategories,
            onDismiss = { categorySheetOpen = false },
            onPick = { category, customId ->
                categorySheetOpen = false
                onSetCategory(category, customId)
            },
        )
    }

    if (pendingDelete) {
        RelayAnnouncementDeleteDialog(
            onDismiss = { pendingDelete = false },
            onConfirm = {
                pendingDelete = false
                onDelete()
            },
        )
    }
}

/**
 * The blocked Relay Official row, for the list's Blocked section:
 * the blocked-conversation treatment (name + "Blocked" only — no
 * preview, no date, no unread pill), tap opens the thread (details
 * reachable there, with Unblock), long-press offers Unblock and
 * Delete. No swipe, like a blocked conversation row.
 */
@Composable
fun RelayAnnouncementBlockedRow(
    summary: RelayAnnouncementsSummary,
    showAvatars: Boolean,
    onOpen: () -> Unit,
    onUnblock: () -> Unit,
    onDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var actionsSheetOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf(false) }
    RelayAnnouncementRowContent(
        summary = summary,
        showAvatars = showAvatars,
        previewLines = 1,
        onOpen = onOpen,
        onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            actionsSheetOpen = true
        },
        blocked = true,
    )
    if (actionsSheetOpen) {
        RelaySheet(onDismissRequest = { actionsSheetOpen = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.announcements_name),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(R.drawable.ic_block),
                            contentDescription = null,
                        )
                    },
                    headlineContent = {
                        Text(stringResource(R.string.action_unblock))
                    },
                    modifier = Modifier.clickable {
                        actionsSheetOpen = false
                        onUnblock()
                    },
                )
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(R.drawable.ic_trash),
                            contentDescription = null,
                            tint = BrandDanger,
                        )
                    },
                    headlineContent = {
                        Text(
                            text = stringResource(R.string.action_delete),
                            color = BrandDanger,
                        )
                    },
                    modifier = Modifier.clickable {
                        actionsSheetOpen = false
                        pendingDelete = true
                    },
                )
            }
        }
    }
    if (pendingDelete) {
        RelayAnnouncementDeleteDialog(
            onDismiss = { pendingDelete = false },
            onConfirm = {
                pendingDelete = false
                onDelete()
            },
        )
    }
}

@Composable
private fun RelayAnnouncementRowContent(
    summary: RelayAnnouncementsSummary,
    showAvatars: Boolean,
    previewLines: Int,
    onOpen: () -> Unit,
    onLongClick: () -> Unit,
    blocked: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val formatters = rememberChatFormatters()
    val textFactor = LocalMessageTextFactor.current
    val previewStyle =
        RelayText.Preview.copy(fontSize = 14.sp, lineHeight = 18.sp).scaledBy(textFactor)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(cs.surface)
            .combinedClickable(onClick = onOpen, onLongClick = onLongClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The avatar and the name/preview column share one top edge
        // (Kristin 2026-12-15): centring each child separately put the
        // name above the avatar whenever the text column was taller
        // (two preview lines). The Box centres the whole block in the
        // 72dp row; inside it the avatar and text start together, for
        // one- and two-line previews alike.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                if (showAvatars) {
                    RelayAnnouncementAvatar()
                    Spacer(Modifier.width(17.dp))
                }
                MessageTextSize {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.announcements_name),
                                style = RelayText.ConvoName.scaledBy(textFactor),
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            // The normal conversation row's mute icon,
                            // next to the name (ic_volume_mute, 14dp).
                            if (summary.muted && !blocked) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_volume_mute),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = cs.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            if (!blocked) {
                                val dateLabel = remember(summary.lastPublishedAt) {
                                    formatters.relativeRowLabel(summary.lastPublishedAt)
                                }
                                FixedTypeSize {
                                    Text(
                                        text = dateLabel,
                                        style = RelayText.Timestamp.copy(
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.size(3.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (blocked) {
                                // Blocked row: name + Blocked only, the
                                // blocked-conversation rule.
                                Text(
                                    text = stringResource(R.string.conversation_blocked_label),
                                    style = previewStyle.copy(fontWeight = FontWeight.SemiBold),
                                    color = blockedTextColor(cs),
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                Text(
                                    text = summary.preview,
                                    style = previewStyle,
                                    color = cs.onSurfaceVariant,
                                    maxLines = previewLines,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (summary.unreadCount > 0) {
                                    Spacer(Modifier.width(8.dp))
                                    AnnouncementUnreadChip(count = summary.unreadCount)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The conversation row's unread pill, same geometry (20dp min, 10dp corners). */
@Composable
private fun AnnouncementUnreadChip(count: Int) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .heightIn(min = 20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(cs.primary)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        FixedTypeSize {
            Text(
                text = if (count > 99) "99+" else count.toString(),
                style = RelayText.BubbleMeta.copy(fontWeight = FontWeight.SemiBold),
                color = cs.onPrimary,
                maxLines = 1,
            )
        }
    }
}

/**
 * The long-press sheet, mirroring the normal conversation menu's
 * relevant rows in its order (Categories, then Mute, then Delete
 * last in red): Mute/Unmute, Categories, Delete. No pin, archive,
 * vault, mark-unread or select-multiple — none of those exist for
 * this conversation.
 */
@Composable
private fun RelayAnnouncementActionsSheet(
    summary: RelayAnnouncementsSummary,
    onDismiss: () -> Unit,
    onToggleMute: () -> Unit,
    onMoveToCategory: () -> Unit,
    onDeleteRequested: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.announcements_name),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            // Assigning to a category is organizing: Pro
            // (Kristin 2026-12-14) — dimmed with the PRO pill
            // on Free, and the tap explains instead of opening
            // the picker. Mute and Delete stay Free.
            val categoryIsPro = rememberIsPro()
            var categoryExplainOpen by remember { mutableStateOf(false) }
            if (categoryExplainOpen) {
                ProExplainDialog(ProFeature.CUSTOM_CATEGORIES) {
                    categoryExplainOpen = false
                }
            }
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.Label, contentDescription = null)
                },
                headlineContent = {
                    Text(stringResource(R.string.custom_category_assign))
                },
                trailingContent = if (categoryIsPro) {
                    null
                } else {
                    ({ ProPill() })
                },
                modifier = Modifier
                    .proDim(categoryIsPro)
                    .clickable {
                        if (categoryIsPro) {
                            onMoveToCategory()
                        } else {
                            categoryExplainOpen = true
                        }
                    },
            )
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.NotificationsOff, contentDescription = null)
                },
                headlineContent = {
                    Text(
                        stringResource(
                            if (summary.muted) R.string.action_unmute else R.string.action_mute,
                        ),
                    )
                },
                modifier = Modifier.clickable(onClick = onToggleMute),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_trash),
                        contentDescription = null,
                        tint = BrandDanger,
                    )
                },
                headlineContent = {
                    Text(
                        text = stringResource(R.string.action_delete),
                        color = BrandDanger,
                    )
                },
                modifier = Modifier.clickable(onClick = onDeleteRequested),
            )
        }
    }
}

/**
 * The category picker, the note rule: the built-in categories, then
 * the user's custom categories, with a check on the current home.
 * Picking Personal clears the explicit category (Personal is the
 * default home). One tap applies and closes — Relay Official sits
 * in exactly one category.
 */
@Composable
private fun RelayAnnouncementCategorySheet(
    summary: RelayAnnouncementsSummary,
    customCategories: List<CustomCategory>,
    onDismiss: () -> Unit,
    onPick: (MessageCategory?, Long?) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.note_move_to_category),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            for (category in MessageCategory.entries) {
                val selected = summary.customCategoryId == null &&
                    (
                        summary.category == category ||
                            (summary.category == null && category == MessageCategory.PERSONAL)
                        )
                ListItem(
                    headlineContent = { Text(categoryLabel(category)) },
                    trailingContent = if (selected) {
                        { Icon(Icons.Outlined.Check, contentDescription = null) }
                    } else {
                        null
                    },
                    modifier = Modifier.clickable {
                        onPick(
                            if (category == MessageCategory.PERSONAL) null else category,
                            null,
                        )
                    },
                )
            }
            for (custom in customCategories) {
                ListItem(
                    headlineContent = { Text(custom.name) },
                    trailingContent = if (summary.customCategoryId == custom.id) {
                        { Icon(Icons.Outlined.Check, contentDescription = null) }
                    } else {
                        null
                    },
                    modifier = Modifier.clickable { onPick(null, custom.id) },
                )
            }
        }
    }
}

/** Delete confirmation, shared by the row, the blocked row and details. */
@Composable
internal fun RelayAnnouncementDeleteDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.announcements_delete_title),
        content = {
            Text(
                text = stringResource(R.string.announcements_delete_body),
                style = RelayText.MessageBody,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            RelayDestructiveButton(
                text = stringResource(R.string.action_delete),
                onClick = onConfirm,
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

/**
 * Relay Official blocked — its item in the list's Blocked section,
 * or nothing while not blocked. Extracted as a [LazyListScope]
 * extension: ConversationsScreen sits at the Detekt complexity
 * ceiling, so the branch lives here.
 */
fun LazyListScope.relayOfficialBlockedItem(
    summary: RelayAnnouncementsSummary?,
    showAvatars: Boolean,
    onOpen: () -> Unit,
    onUnblock: () -> Unit,
    onDelete: () -> Unit,
) {
    if (summary != null) {
        item(key = "relay-announcements-blocked", contentType = "blocked-row") {
            RelayAnnouncementBlockedRow(
                summary = summary,
                showAvatars = showAvatars,
                onOpen = onOpen,
                onUnblock = onUnblock,
                onDelete = onDelete,
            )
        }
    }
}
