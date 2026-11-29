/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoDelete
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.theme.BubbleColorPalette
import com.relay.sms.ui.theme.RelayText

/**
 * Round 64 — the custom-category long-press sheet (Mute, Mark all as
 * read, Delete after 24h, Delete all messages). The twin of
 * [CategoryActionsSheet] for a user-created category: same rows, same
 * order (round 63: Mute, Mark all as read, Delete after 24h, Delete
 * all messages at the bottom), titled with the category's user-chosen
 * name instead of a classifier label.
 */
@Composable
fun CustomCategoryActionsSheet(
    categoryName: String,
    muted: Boolean,
    autoDeleteEnabled: Boolean,
    onDismiss: () -> Unit,
    onToggleMute: () -> Unit,
    onDeleteAllRequested: () -> Unit,
    onMarkAllRead: () -> Unit,
    onToggleAutoDelete: () -> Unit,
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
                text = categoryName,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.NotificationsOff, contentDescription = null)
                },
                headlineContent = {
                    Text(
                        stringResource(
                            if (muted) R.string.action_unmute else R.string.action_mute,
                        ),
                    )
                },
                modifier = Modifier.clickable(onClick = onToggleMute),
            )
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.MarkEmailRead, contentDescription = null)
                },
                headlineContent = {
                    Text(stringResource(R.string.action_mark_all_read))
                },
                modifier = Modifier.clickable(onClick = onMarkAllRead),
            )
            ListItem(
                leadingContent = {
                    Icon(Icons.Outlined.AutoDelete, contentDescription = null)
                },
                headlineContent = {
                    Text(stringResource(R.string.category_menu_auto_delete_24h))
                },
                trailingContent = {
                    Switch(
                        checked = autoDeleteEnabled,
                        onCheckedChange = { onToggleAutoDelete() },
                    )
                },
                modifier = Modifier.clickable(onClick = onToggleAutoDelete),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        painterResource(R.drawable.ic_trash),
                        contentDescription = null,
                        tint = cs.error,
                    )
                },
                headlineContent = {
                    Text(
                        stringResource(R.string.category_menu_delete_all),
                        color = cs.error,
                    )
                },
                modifier = Modifier.clickable(onClick = onDeleteAllRequested),
            )
        }
    }
}

/**
 * Round 64 — confirmation for "Delete all messages" in a custom
 * category. The category itself stays; only its messages are erased.
 * Destructive confirm button, like the conversation-delete dialog.
 * `categoryName` is null while the dialog is closed.
 */
@Composable
fun DeleteAllCustomCategoryConfirmDialog(
    categoryName: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (categoryName != null) {
        RelayDialog(
            onDismissRequest = onDismiss,
            title = stringResource(R.string.category_delete_all_title),
            content = {
                Text(
                    text = stringResource(R.string.category_delete_all_body, categoryName),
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
}

/**
 * Round 64 — the assign sheet: a conversation's custom categories.
 * A checkbox row per custom category (checked = assigned), tapping a
 * row toggles the assignment immediately. The "New category" row
 * opens the create dialog; confirming it creates the category AND
 * assigns this conversation to it in one step. The sheet stays open
 * while toggling (the checkboxes show the change); it closes from
 * the sheet's own dismiss.
 */
@Composable
fun CategoryAssignSheet(
    categories: List<CustomCategory>,
    assignedIds: Set<Long>,
    onToggleAssignment: (categoryId: Long, assign: Boolean) -> Unit,
    onCreateCategory: (name: String, colorArgb: Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    var createOpen by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.custom_category_assign),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            if (categories.isEmpty()) {
                Text(
                    text = stringResource(R.string.custom_category_assign_empty),
                    style = RelayText.MessageBody,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            for (category in categories) {
                val assigned = category.id in assignedIds
                ListItem(
                    leadingContent = {
                        // A cross-module public property does not
                        // smart-cast: capture it in a local first.
                        val colorArgb = category.colorArgb
                        if (colorArgb != null) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(Color(colorArgb)),
                            )
                        }
                    },
                    headlineContent = { Text(category.name) },
                    trailingContent = {
                        Checkbox(
                            checked = assigned,
                            onCheckedChange = {
                                onToggleAssignment(category.id, !assigned)
                            },
                        )
                    },
                    modifier = Modifier.clickable {
                        onToggleAssignment(category.id, !assigned)
                    },
                )
            }
            ListItem(
                leadingContent = { Icon(Icons.Outlined.Add, contentDescription = null) },
                headlineContent = { Text(stringResource(R.string.custom_category_new)) },
                modifier = Modifier.clickable { createOpen = true },
            )
        }
    }
    if (createOpen) {
        CustomCategoryEditDialog(
            currentName = null,
            currentColorArgb = null,
            onDismiss = { createOpen = false },
            onConfirm = { name, colorArgb ->
                onCreateCategory(name, colorArgb)
                createOpen = false
            },
        )
    }
}

/**
 * Round 64 — the create / rename dialog for a custom category: a
 * name field plus the closed colour palette (the same WCAG-safe
 * palette as the per-chat bubble colour, plus "No colour"). The
 * confirm button is disabled while the name is blank. Used by the
 * assign sheet ("New category") and by the management screen
 * (create + rename). `currentName == null` = create; otherwise
 * rename.
 */
@Composable
fun CustomCategoryEditDialog(
    currentName: String?,
    currentColorArgb: Int?,
    onDismiss: () -> Unit,
    onConfirm: (name: String, colorArgb: Int?) -> Unit,
) {
    var name by remember { mutableStateOf(currentName.orEmpty()) }
    var selectedColor by remember { mutableStateOf<Color?>(currentColorArgb?.let { Color(it) }) }
    val isCreate = currentName == null
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(
            if (isCreate) R.string.custom_category_new else R.string.custom_category_rename,
        ),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                RelayTextField(
                    value = name,
                    onValueChange = { name = it.take(CUSTOM_CATEGORY_NAME_MAX) },
                    singleLine = true,
                    placeholder = stringResource(R.string.custom_category_name_hint),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.custom_category_color),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // The palette row wraps: 11 swatches at 32dp would
                // overflow a narrow dialog in a single Row.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // "No colour" — the first swatch, an empty ring.
                    ColorSwatch(
                        color = null,
                        selected = selectedColor == null,
                        contentDescription = stringResource(
                            R.string.custom_category_no_color,
                        ),
                        onClick = { selectedColor = null },
                    )
                    for (option in BubbleColorPalette.OPTIONS) {
                        ColorSwatch(
                            color = option.color,
                            selected = selectedColor == option.color,
                            contentDescription = stringResource(option.nameRes),
                            onClick = { selectedColor = option.color },
                        )
                    }
                }
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_save),
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) {
                        onConfirm(trimmed, selectedColor?.toArgb())
                    }
                },
                confirm = true,
                enabled = name.trim().isNotEmpty(),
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

/** Round 64 — one colour swatch in the category dialog's palette row. */
@Composable
private fun ColorSwatch(
    color: Color?,
    selected: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(color ?: cs.surfaceContainerHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Outlined.Check,
                contentDescription = contentDescription,
                tint = if (color == null) cs.onSurface else Color.White,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Round 64 — the longest a custom category name may be (same cap as a group name). */
const val CUSTOM_CATEGORY_NAME_MAX: Int = 50
