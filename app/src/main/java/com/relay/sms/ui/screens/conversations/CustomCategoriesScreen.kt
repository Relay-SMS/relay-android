/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoDelete
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.settings.VerificationCodeRetention
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.screens.settings.VerificationCodeRetentionSection
import com.relay.sms.ui.theme.RelayText

/**
 * Round 64 — the categories management screen: the user's custom
 * categories in their order. Tapping a row renames it (dialog with
 * the name + colour palette); the up/down arrows reorder it; the
 * trash icon deletes it (confirm dialog — the conversations are
 * kept, they only lose the category). The + button creates one.
 * Reached from the tab row's "+" circle and from Settings →
 * Appearance, both gate-checked (paid-gate hook point 3) before
 * navigating here.
 *
 * Round 67 — the screen lists the built-in filter categories too,
 * in ONE order with the customs: each category is a gray rounded
 * box (the Settings group grey) holding its own options — mute /
 * unmute, mark all as read, delete all messages, delete after 24h.
 * The OTP box carries the verification-code retention instead of
 * delete after 24h. A built-in can be renamed (display name only —
 * the classifier still files by the enum) and reordered, never
 * deleted; a renamed built-in shows a sub-text saying what it does.
 * A category with a colour takes the whole box background in that
 * colour (white text); the little colour dot is gone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomCategoriesScreen(
    onBack: () -> Unit,
    viewModel: CustomCategoriesViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val retention by viewModel.retention.collectAsStateWithLifecycle()
    val isClientMode by viewModel.isClientMode.collectAsStateWithLifecycle()
    val filterRules by viewModel.filterRules.collectAsStateWithLifecycle()
    val customCategories by viewModel.customCategories.collectAsStateWithLifecycle()
    val isPro by viewModel.isPro.collectAsStateWithLifecycle()
    var createOpen by remember { mutableStateOf(false) }
    var renameFor by remember { mutableStateOf<CategoryManageItem?>(null) }
    var confirmDeleteFor by remember { mutableStateOf<CategoryManageItem?>(null) }
    var confirmDeleteAllFor by remember { mutableStateOf<CategoryManageItem?>(null) }
    val cs = MaterialTheme.colorScheme

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.custom_categories_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { createOpen = true },
                modifier = Modifier.size(56.dp),
                shape = androidx.compose.material3.FloatingActionButtonDefaults.shape,
                containerColor = com.relay.sms.ui.theme.brandBlue(),
                contentColor = com.relay.sms.ui.theme.onBrandBlue(),
            ) {
                Icon(
                    Icons.Outlined.Add,
                    contentDescription = stringResource(R.string.custom_category_new),
                    modifier = Modifier.size(24.dp),
                )
            }
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            items(items, key = { it.key.storageKey() }) { item ->
                CategoryManageBox(
                    item = item,
                    isFirst = item == items.first(),
                    isLast = item == items.last(),
                    retention = retention,
                    onRename = { renameFor = item },
                    onMoveUp = { viewModel.moveItem(item, -1) },
                    onMoveDown = { viewModel.moveItem(item, 1) },
                    onDelete = { confirmDeleteFor = item },
                    onToggleMute = { viewModel.toggleMute(item) },
                    onMarkAllRead = { viewModel.markAllRead(item) },
                    // Client mode: Delete-all gated off (no
                    // delete frame to the hub).
                    onDeleteAllRequested = if (isClientMode) {
                        null
                    } else {
                        { confirmDeleteAllFor = item }
                    },
                    onToggleAutoDelete = { viewModel.toggleAutoDelete(item) },
                    onSetRetention = viewModel::setVerificationCodeRetention,
                )
            }
            // Relay Pro — the custom filter rules, below the
            // category boxes they file into.
            item(key = "custom_filters") {
                CustomFiltersSection(
                    rules = filterRules,
                    customCategories = customCategories,
                    isPro = isPro,
                    onSave = viewModel::saveFilterRule,
                    onSetEnabled = viewModel::setFilterRuleEnabled,
                    onDelete = viewModel::deleteFilterRule,
                )
            }
        }
    }

    if (createOpen) {
        CustomCategoryEditDialog(
            currentName = null,
            currentColorArgb = null,
            onDismiss = { createOpen = false },
            onConfirm = { name, colorArgb ->
                viewModel.create(name, colorArgb)
                createOpen = false
            },
        )
    }
    val renameTarget = renameFor
    if (renameTarget != null) {
        val builtin = renameTarget.builtin
        CustomCategoryEditDialog(
            currentName = renameTarget.name
                ?: builtin?.let { categoryLabel(it) },
            currentColorArgb = renameTarget.colorArgb,
            onDismiss = { renameFor = null },
            onConfirm = { name, colorArgb ->
                if (builtin != null) {
                    viewModel.renameBuiltin(builtin, name)
                } else if (renameTarget.key is CategoryManageKey.Custom) {
                    viewModel.rename(renameTarget.key.id, name, colorArgb)
                }
                renameFor = null
            },
            // A built-in rename has no colour to pick.
            showColor = builtin == null,
        )
    }
    val deleteTarget = confirmDeleteFor
    if (deleteTarget != null && deleteTarget.key is CategoryManageKey.Custom) {
        RelayDialog(
            onDismissRequest = { confirmDeleteFor = null },
            title = stringResource(R.string.custom_category_delete_title),
            content = {
                Text(
                    text = stringResource(
                        R.string.custom_category_delete_body,
                        deleteTarget.name.orEmpty(),
                    ),
                    style = RelayText.MessageBody,
                    color = cs.onSurface,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        viewModel.delete(deleteTarget.key.id)
                        confirmDeleteFor = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { confirmDeleteFor = null },
                )
            },
        )
    }
    val deleteAllTarget = confirmDeleteAllFor
    if (deleteAllTarget != null) {
        DeleteAllCustomCategoryConfirmDialog(
            categoryName = deleteAllTarget.name
                ?: deleteAllTarget.builtin?.let { categoryLabel(it) },
            onDismiss = { confirmDeleteAllFor = null },
            onConfirm = {
                viewModel.deleteAllMessages(deleteAllTarget)
                confirmDeleteAllFor = null
            },
        )
    }
}

/**
 * Round 67 — one category box: the gray Settings-group background
 * with rounded edges, or the category's whole colour when one is set
 * (white text then — the palette is WCAG AA against white). The
 * header row (name + up/down + delete) opens the rename dialog on
 * tap; below it, the box's own options — mute / unmute, mark all as
 * read, delete all messages, and delete after 24h, or the
 * verification-code retention for OTP.
 */
@Composable
private fun CategoryManageBox(
    item: CategoryManageItem,
    isFirst: Boolean,
    isLast: Boolean,
    retention: VerificationCodeRetention,
    onRename: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onToggleMute: () -> Unit,
    onMarkAllRead: () -> Unit,
    /** Null in client mode: Delete-all is gated off on a linked device. */
    onDeleteAllRequested: (() -> Unit)?,
    onToggleAutoDelete: () -> Unit,
    onSetRetention: (VerificationCodeRetention) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // The Settings group grey: one step lighter in dark mode, same
    // surface-luminance split as RelayGroupItem.
    val surfaceLuma = 0.2126f * cs.surface.red + 0.7152f * cs.surface.green +
        0.0722f * cs.surface.blue
    val gray = if (surfaceLuma < 0.5f) cs.surfaceContainerHigh else cs.surfaceContainer
    val color = item.colorArgb?.let { Color(it) }
    val boxColor = color ?: gray
    val onBox = if (color != null) Color.White else cs.onSurface
    val onBoxVariant = if (color != null) Color.White.copy(alpha = 0.8f) else cs.onSurfaceVariant
    val destructive = if (color != null) Color.White else cs.error
    val title = item.name ?: item.builtin?.let { categoryLabel(it) }.orEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(boxColor)
            .padding(vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onRename)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = onBox,
                )
                val descriptionRes = item.descriptionRes
                if (descriptionRes != null) {
                    Text(
                        text = stringResource(descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = onBoxVariant,
                    )
                }
            }
            IconButton(onClick = onMoveUp, enabled = !isFirst) {
                Icon(
                    Icons.Outlined.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.custom_category_move_up),
                    tint = onBox,
                )
            }
            IconButton(onClick = onMoveDown, enabled = !isLast) {
                Icon(
                    Icons.Outlined.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.custom_category_move_down),
                    tint = onBox,
                )
            }
            if (item.canDelete) {
                IconButton(onClick = onDelete) {
                    Icon(
                        painterResource(R.drawable.ic_trash),
                        contentDescription = stringResource(R.string.custom_category_delete),
                        tint = destructive,
                    )
                }
            }
        }
        HorizontalDivider(
            color = onBox.copy(alpha = 0.12f),
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        CategoryBoxOption(
            icon = Icons.Outlined.NotificationsOff,
            label = stringResource(
                if (item.muted) R.string.action_unmute else R.string.action_mute,
            ),
            textColor = onBox,
            onClick = onToggleMute,
        )
        CategoryBoxOption(
            icon = Icons.Outlined.MarkEmailRead,
            label = stringResource(R.string.action_mark_all_read),
            textColor = onBox,
            onClick = onMarkAllRead,
        )
        if (item.isOtp) {
            // OTP keeps mute / mark-all-read / delete-all, but the
            // retention picker replaces delete after 24h: a code
            // deleted after 24h by one rule and kept by the other
            // would be two rules fighting over one message.
            VerificationCodeRetentionSection(
                retention = retention,
                onSetRetention = onSetRetention,
            )
        } else {
            CategoryBoxOption(
                icon = Icons.Outlined.AutoDelete,
                label = stringResource(R.string.category_menu_auto_delete_24h),
                textColor = onBox,
                onClick = onToggleAutoDelete,
                trailing = {
                    Switch(
                        checked = item.autoDeleteEnabled,
                        onCheckedChange = { onToggleAutoDelete() },
                    )
                },
            )
        }
        if (onDeleteAllRequested != null) {
            CategoryBoxOption(
                iconPainter = painterResource(R.drawable.ic_trash),
                label = stringResource(R.string.category_menu_delete_all),
                textColor = destructive,
                onClick = onDeleteAllRequested,
            )
        }
    }
}

/** Round 67 — one option row inside a category box. */
@Composable
private fun CategoryBoxOption(
    icon: ImageVector? = null,
    iconPainter: androidx.compose.ui.graphics.painter.Painter? = null,
    label: String,
    textColor: Color,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = textColor,
                modifier = Modifier.size(24.dp),
            )
        } else if (iconPainter != null) {
            Icon(
                painter = iconPainter,
                contentDescription = null,
                tint = textColor,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = textColor,
            modifier = Modifier
                .weight(1f)
                .padding(start = 16.dp),
        )
        if (trailing != null) trailing()
    }
}
