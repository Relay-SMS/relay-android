/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Label
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PushPin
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
import androidx.compose.ui.graphics.Color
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
import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.domain.model.Note
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.isVideoPreview
import com.relay.sms.ui.screens.conversations.categoryLabel
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.BrandDanger
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.LocalMessageTextFactor
import com.relay.sms.ui.theme.MessageTextSize
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.scaledBy
import com.relay.sms.ui.util.relativeRowLabel
import com.relay.sms.ui.util.rememberChatFormatters

/**
 * Notes — the list row for a note: the [ConversationRow] layout
 * (72dp, 16dp inset, 48dp avatar, 17dp avatar-text gap, name over
 * preview, relative date right) with the note avatar (soft-green
 * tint + note glyph, carrying the lock badge of an encrypted row —
 * a note is encrypted) and NO unread badge, NO mute icon, NO "Blocked"
 * label — a note has none of those.
 *
 * The preview follows the conversation rule: the draft (with the
 * "Draft: " prefix) wins over the last entry; an attachment-only
 * entry falls back to the attachment label; an empty note shows
 * nothing.
 */
@Composable
fun NoteRow(
    note: Note,
    onClick: () -> Unit,
    showAvatars: Boolean = true,
    previewLines: Int = 1,
    onLongClick: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val formatters = rememberChatFormatters()
    val textFactor = LocalMessageTextFactor.current
    val previewStyle =
        RelayText.Preview.copy(fontSize = 14.sp, lineHeight = 18.sp).scaledBy(textFactor)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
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
                    // Round 56, item 18 — the lock badge on a note row's
                    // avatar, the same badge as an encrypted conversation
                    // row ([ConversationRow]): a note is encrypted, so its
                    // avatar carries the lock — an 18dp surface disc
                    // overlapping the bottom-right, `ic_lock_encrypted`
                    // 9x11dp in `onSurface`. The note glyph itself is
                    // unchanged.
                    Box {
                        RelayAvatar(
                            label = note.title,
                            size = 48.dp,
                            isNote = true,
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = 2.dp, y = 2.dp)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(cs.surface),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_lock_encrypted),
                                contentDescription = null,
                                tint = cs.onSurface,
                                modifier = Modifier.size(9.dp, 11.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(17.dp))
                }
                MessageTextSize {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = note.title,
                                style = RelayText.ConvoName.scaledBy(textFactor),
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            // Round 62 — a pinned note shows its pin: until
                            // now pinning one changed nothing visible (no
                            // icon, only the sort order), so a pin tap read
                            // as "never pins". Same tiny outline icon the
                            // conversation row uses for mute, next to the
                            // title; decorative (the row is announced by
                            // its title).
                            if (note.pinned) {
                                Icon(
                                    imageVector = Icons.Outlined.PushPin,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = cs.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            val sortKey = note.lastMessageAt ?: note.createdAt
                            val dateLabel = remember(sortKey) {
                                formatters.relativeRowLabel(sortKey)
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
                        Spacer(Modifier.size(3.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val draftText = note.draft
                            val preview = hideSignalPackLink(
                                note.lastMessagePreview.orEmpty(),
                            )
                            val videoPreview = draftText.isNullOrBlank() &&
                                isVideoPreview(preview)
                            // Sticker preview: Relay's sticker icon,
                            // never the tag emoji marker, matching
                            // the conversation row.
                            val stickerPreview = draftText.isNullOrBlank() &&
                                preview.startsWith("🏷️")
                            if (videoPreview) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_videocam),
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .align(Alignment.Top)
                                        .padding(top = 1.dp)
                                        .size(16.dp),
                                )
                                Spacer(Modifier.size(4.dp))
                            }
                            if (stickerPreview) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sticker),
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .align(Alignment.Top)
                                        .padding(top = 1.dp)
                                        .size(16.dp),
                                )
                                Spacer(Modifier.size(4.dp))
                            }
                            Text(
                                text = if (!draftText.isNullOrBlank()) {
                                    stringResource(R.string.conversations_draft_prefix, draftText)
                                } else if (videoPreview) {
                                    stringResource(R.string.client_notif_media_video)
                                } else if (stickerPreview) {
                                    preview.removePrefix("🏷️ ")
                                } else if (preview.isBlank() && note.lastMessageAt != null) {
                                    stringResource(R.string.conversations_preview_attachment)
                                } else {
                                    preview
                                },
                                style = previewStyle,
                                color = cs.onSurfaceVariant,
                                maxLines = previewLines,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Notes — the swipeable note row: a slim mirror of
 * `SwipeableConversationRow` (which is private to ConversationsScreen
 * and Conversation-typed — generalising it would drag the block
 * dialog, rename dialog, vault and mute paths into the merge).
 *
 *   - swipe right → delete confirmation (never a silent delete);
 *   - swipe left → open the note;
 *   - long-press → the note actions sheet (Pin / Archive / Delete
 *     only — no mute, no block, no mark-unread, no multi-select).
 *
 * The left-swipe one-shot lock is the conversation row's (v1.23.2):
 * `confirmValueChange` fires on every drag frame past the threshold,
 * so without the lock one swipe would stack N copies of the thread.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwipeableNoteRow(
    note: Note,
    showAvatars: Boolean,
    previewLines: Int,
    onOpenNote: () -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleArchive: () -> Unit,
    onToggleVault: () -> Unit = {},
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
                    // Swipe right → ask for confirmation, do not dismiss yet.
                    pendingDelete = true
                    false
                }

                SwipeToDismissBoxValue.EndToStart -> {
                    // Swipe left → open the note. Snap back.
                    if (!swipeOpenConsumed) {
                        swipeOpenConsumed = true
                        onOpenNote()
                    }
                    false
                }

                SwipeToDismissBoxValue.Settled -> false
            }
        },
        positionalThreshold = { distance -> distance * 0.35f },
    )
    // Re-arm the lock once the row is back at rest (`currentValue`
    // never moves — the veto always wins — so `targetValue` is the
    // signal, like the conversation row).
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
                    val iconTint = if (dir == SwipeToDismissBoxValue.EndToStart) {
                        cs.onPrimary
                    } else {
                        Color.White
                    }
                    Icon(
                        painter = icon,
                        contentDescription = null,
                        tint = iconTint,
                    )
                }
            }
        },
    ) {
        NoteRow(
            note = note,
            onClick = onOpenNote,
            showAvatars = showAvatars,
            previewLines = previewLines,
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                actionsSheetOpen = true
            },
        )
    }

    if (actionsSheetOpen) {
        NoteActionsSheet(
            note = note,
            onDismiss = { actionsSheetOpen = false },
            onTogglePin = {
                actionsSheetOpen = false
                onTogglePin()
            },
            onToggleArchive = {
                actionsSheetOpen = false
                onToggleArchive()
            },
            onDeleteRequested = {
                actionsSheetOpen = false
                pendingDelete = true
            },
            onToggleVault = {
                actionsSheetOpen = false
                onToggleVault()
            },
            onMoveToCategory = {
                actionsSheetOpen = false
                categorySheetOpen = true
            },
        )
    }

    if (categorySheetOpen) {
        NoteCategorySheet(
            note = note,
            customCategories = customCategories,
            onDismiss = { categorySheetOpen = false },
            onPick = { category, customId ->
                categorySheetOpen = false
                onSetCategory(category, customId)
            },
        )
    }

    if (pendingDelete) {
        RelayDialog(
            onDismissRequest = { pendingDelete = false },
            title = stringResource(R.string.note_delete_title),
            content = {
                Text(
                    text = stringResource(R.string.note_delete_body),
                    style = RelayText.MessageBody,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        pendingDelete = false
                        onDelete()
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { pendingDelete = false },
                )
            },
        )
    }
}

/**
 * Notes — the long-press sheet: Pin / Archive / Delete only. No
 * mute (a note never notifies), no block, no mark-unread (a note is
 * never unread), no multi-select (notes never join the bulk move).
 */
@Composable
private fun NoteActionsSheet(
    note: Note,
    onDismiss: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleArchive: () -> Unit,
    onDeleteRequested: () -> Unit,
    onToggleVault: () -> Unit = {},
    onMoveToCategory: () -> Unit = {},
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
                text = note.title,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.PushPin, contentDescription = null)
                },
                headlineContent = {
                    Text(
                        stringResource(
                            if (note.pinned) R.string.action_unpin else R.string.action_pin,
                        ),
                    )
                },
                modifier = Modifier.clickable(onClick = onTogglePin),
            )
            ListItem(
                leadingContent = {
                    Icon(painterResource(R.drawable.ic_archive_outline), contentDescription = null)
                },
                headlineContent = {
                    Text(
                        stringResource(
                            if (note.archived) R.string.action_unarchive else R.string.action_archive,
                        ),
                    )
                },
                modifier = Modifier.clickable(onClick = onToggleArchive),
            )
            // Vault expiry policy: moving a note INTO the Vault is
            // disabled/grayed with the PRO pill for free users;
            // moving out stays free and full-strength.
            val noteVaultIsPro = rememberIsPro()
            val noteVaultGated = !noteVaultIsPro && !note.inVault
            var noteVaultExplainOpen by remember { mutableStateOf(false) }
            if (noteVaultExplainOpen) {
                ProExplainDialog(ProFeature.VAULT) {
                    noteVaultExplainOpen = false
                }
            }
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.Lock, contentDescription = null)
                },
                headlineContent = {
                    Text(
                        stringResource(
                            if (note.inVault) {
                                R.string.vault_move_out
                            } else {
                                R.string.vault_move_in
                            },
                        ),
                    )
                },
                trailingContent = if (noteVaultGated) {
                    ({ ProPill() })
                } else {
                    null
                },
                modifier = Modifier
                    .proDim(!noteVaultGated)
                    .clickable {
                        if (noteVaultGated) {
                            noteVaultExplainOpen = true
                        } else {
                            onToggleVault()
                        }
                    },
            )
            // Assigning a note to a category is organizing:
            // Pro (Kristin 2026-12-14) — dimmed with the PRO
            // pill on Free, and the tap explains instead of
            // opening the picker.
            val noteCategoryIsPro = rememberIsPro()
            var noteCategoryExplainOpen by remember { mutableStateOf(false) }
            if (noteCategoryExplainOpen) {
                ProExplainDialog(ProFeature.CUSTOM_CATEGORIES) {
                    noteCategoryExplainOpen = false
                }
            }
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.Label, contentDescription = null)
                },
                headlineContent = {
                    Text(stringResource(R.string.note_move_to_category))
                },
                trailingContent = if (noteCategoryIsPro) {
                    null
                } else {
                    ({ ProPill() })
                },
                modifier = Modifier
                    .proDim(noteCategoryIsPro)
                    .clickable {
                        if (noteCategoryIsPro) {
                            onMoveToCategory()
                        } else {
                            noteCategoryExplainOpen = true
                        }
                    },
            )
            ListItem(
                leadingContent = {
                    Icon(
                        painterResource(R.drawable.ic_trash),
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
 * Note category/Vault — the category picker: the built-in
 * categories, then the user's custom categories, with a check on
 * the note's current home. Picking Personal clears the explicit
 * category (Personal is the default home). One tap applies and
 * closes — a note sits in exactly one category.
 */
@Composable
private fun NoteCategorySheet(
    note: Note,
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
                val selected = note.customCategoryId == null &&
                    (
                        note.category == category ||
                            (note.category == null && category == MessageCategory.PERSONAL)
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
                    trailingContent = if (note.customCategoryId == custom.id) {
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
