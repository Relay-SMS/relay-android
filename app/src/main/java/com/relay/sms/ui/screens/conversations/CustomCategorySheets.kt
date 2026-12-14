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
import androidx.compose.foundation.layout.Row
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
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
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
    /** Null in client mode: Delete-all is gated off on a linked device (no delete frame). */
    onDeleteAllRequested: (() -> Unit)?,
    onMarkAllRead: () -> Unit,
    onToggleAutoDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isPro = rememberIsPro()
    var proExplainOpen by remember { mutableStateOf(false) }
    // Enabling delete-after-24h is Pro; already enabled is
    // grandfathered and turning it off stays free.
    val autoDeleteGated = !isPro && !autoDeleteEnabled
    val toggleAutoDelete = {
        if (autoDeleteGated) proExplainOpen = true else onToggleAutoDelete()
    }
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.category_menu_auto_delete_24h))
                        if (autoDeleteGated) {
                            ProPill(Modifier.padding(start = 8.dp))
                        }
                    }
                },
                trailingContent = {
                    Switch(
                        checked = autoDeleteEnabled,
                        onCheckedChange = { toggleAutoDelete() },
                    )
                },
                modifier = Modifier
                    .proDim(!autoDeleteGated)
                    .clickable(onClick = toggleAutoDelete),
            )
            if (onDeleteAllRequested != null) {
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
    if (proExplainOpen) {
        ProExplainDialog(ProFeature.AUTO_DELETE_24H) { proExplainOpen = false }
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
 * Round 67 — the assign sheet: a conversation's categories, now
 * multi-select across BOTH kinds — the built-in filter categories
 * (in the user's order, with renamed labels) and the custom ones.
 * The checkboxes start from the conversation's EFFECTIVE categories
 * (its explicit assignment, or its classifier category when it has
 * none), and Save writes the whole set at once as the new explicit
 * assignment: the conversation then shows ONLY in the checked
 * categories. Saving nothing checked clears the assignment, and the
 * conversation falls back to its classifier category. The "New
 * category" row creates the category and checks it here; the
 * assignment itself still lands on Save, like the rest.
 */
@Composable
fun CategoryAssignSheet(
    conversationId: Long,
    categories: List<CustomCategory>,
    assignedIds: Set<Long>,
    initialBuiltinCategories: Set<MessageCategory>,
    builtinDisplayNames: Map<MessageCategory, String>,
    builtinOrder: List<MessageCategory>,
    onSaveAssignment: (builtinCategories: Set<MessageCategory>, customCategoryIds: List<Long>) -> Unit,
    onCreateCategory: (name: String, colorArgb: Int?, onCreated: (Long) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var createOpen by remember { mutableStateOf(false) }
    // Organizing is Pro for built-ins and customs alike (Kristin
    // 2026-12-14): the long-press row prompts instead of opening
    // this sheet on Free, and every toggle here prompts too, so
    // no path assigns for free. Existing assignments stay as
    // they are — visible in the checked boxes, not editable.
    val isPro = rememberIsPro()
    var proExplainOpen by remember { mutableStateOf(false) }
    // The sheet is keyed on the conversation: a new long-press target
    // resets the local checkboxes to that conversation's effective
    // categories instead of keeping the previous target's edits.
    var checkedBuiltins by remember(conversationId) {
        mutableStateOf(initialBuiltinCategories)
    }
    var checkedCustoms by remember(conversationId) {
        mutableStateOf(assignedIds)
    }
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
            for (category in builtinOrder) {
                val checked = category in checkedBuiltins
                val toggle = {
                    if (isPro) {
                        checkedBuiltins = if (checked) {
                            checkedBuiltins - category
                        } else {
                            checkedBuiltins + category
                        }
                    } else {
                        proExplainOpen = true
                    }
                }
                ListItem(
                    headlineContent = {
                        Row {
                            Text(builtinDisplayNames[category] ?: categoryLabel(category))
                            if (!isPro) ProPill(Modifier.padding(start = 8.dp))
                        }
                    },
                    trailingContent = {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { toggle() },
                        )
                    },
                    modifier = Modifier.proDim(isPro).clickable { toggle() },
                )
            }
            for (category in categories) {
                val assigned = category.id in checkedCustoms
                val toggle = {
                    if (isPro) {
                        checkedCustoms = if (assigned) {
                            checkedCustoms - category.id
                        } else {
                            checkedCustoms + category.id
                        }
                    } else {
                        proExplainOpen = true
                    }
                }
                ListItem(
                    headlineContent = {
                        Row {
                            Text(category.name)
                            if (!isPro) ProPill(Modifier.padding(start = 8.dp))
                        }
                    },
                    trailingContent = {
                        Checkbox(checked = assigned, onCheckedChange = { toggle() })
                    },
                    modifier = Modifier.proDim(isPro).clickable { toggle() },
                )
            }
            ListItem(
                leadingContent = { Icon(Icons.Outlined.Add, contentDescription = null) },
                headlineContent = {
                    Row {
                        Text(stringResource(R.string.custom_category_new))
                        if (!isPro) ProPill(Modifier.padding(start = 8.dp))
                    }
                },
                modifier = Modifier.proDim(isPro).clickable {
                    if (isPro) createOpen = true else proExplainOpen = true
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = onDismiss,
                )
                RelayPillButton(
                    text = stringResource(R.string.action_save),
                    onClick = {
                        if (isPro) {
                            onSaveAssignment(checkedBuiltins, checkedCustoms.toList())
                            onDismiss()
                        } else {
                            proExplainOpen = true
                        }
                    },
                    modifier = Modifier.proDim(isPro),
                )
            }
        }
    }
    if (proExplainOpen) {
        ProExplainDialog(ProFeature.CUSTOM_CATEGORIES) { proExplainOpen = false }
    }
    if (createOpen) {
        CustomCategoryEditDialog(
            currentName = null,
            currentColorArgb = null,
            onDismiss = { createOpen = false },
            onConfirm = { name, colorArgb ->
                onCreateCategory(name, colorArgb) { id ->
                    checkedCustoms = checkedCustoms + id
                }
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
    // Round 67 — a built-in rename has no colour: the palette hides
    // and the returned colour is ignored by the caller.
    showColor: Boolean = true,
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
                if (showColor) {
                    Text(
                        text = stringResource(R.string.custom_category_color),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // The palette row wraps: 16 swatches at 32dp would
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
            }
        },
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.action_save),
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) {
                        onConfirm(trimmed, selectedColor?.toArgb())
                    }
                },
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
internal fun ColorSwatch(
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
