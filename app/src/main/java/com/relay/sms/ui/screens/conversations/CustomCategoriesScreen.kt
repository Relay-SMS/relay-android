/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.ui.components.DragReorderFlow
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue

/**
 * Categories overhaul — the categories management screen: every
 * category (built-in + custom, one order) as a bordered pill
 * wrapping over multiple rows, drag-reordered by its menu
 * handle in one continuous gesture (no tiny up/down arrows).
 * The chosen pill fills with its colour (brand blue when it has
 * none); its three dots open the full-screen details editor
 * (name, manual include/exclude chats, colour, only unread,
 * include muted, mute notifications, mark all as read, delete
 * all messages, delete after 24h / OTP retention, delete
 * category at the bottom, Save). The + button creates a
 * category; the custom filter rules stay below the pills.
 * Reached from the tab row's "+" circle and from Settings,
 * both gate-checked before navigating here.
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
    val chats by viewModel.conversations.collectAsStateWithLifecycle()
    val includedByKey by viewModel.includedIdsByKey.collectAsStateWithLifecycle()
    var createOpen by remember { mutableStateOf(false) }
    var chosenKey by remember { mutableStateOf<String?>(null) }
    var detailsKey by remember { mutableStateOf<String?>(null) }
    var confirmDeleteFor by remember { mutableStateOf<CategoryManageItem?>(null) }
    var confirmDeleteAllFor by remember { mutableStateOf<CategoryManageItem?>(null) }
    val cs = MaterialTheme.colorScheme
    val detailsItem = items.firstOrNull { it.key.storageKey() == detailsKey }
    if (detailsItem != null) {
        CategoryDetailsScreen(
            item = detailsItem,
            chats = chats,
            includedIds = includedByKey[detailsItem.key.storageKey()].orEmpty(),
            retention = retention,
            isClientMode = isClientMode,
            onBack = { detailsKey = null },
            onSave = { draft ->
                viewModel.saveDetails(detailsItem, draft)
                detailsKey = null
            },
            onMarkAllRead = { viewModel.markAllRead(detailsItem) },
            onDeleteAllRequested = if (isClientMode) {
                null
            } else {
                { confirmDeleteAllFor = detailsItem }
            },
            onDeleteRequested = { confirmDeleteFor = detailsItem },
            onSetRetention = viewModel::setVerificationCodeRetention,
        )
        CategoryConfirmDialogs(
            confirmDeleteFor = confirmDeleteFor,
            confirmDeleteAllFor = confirmDeleteAllFor,
            onDismissDelete = { confirmDeleteFor = null },
            onDismissDeleteAll = { confirmDeleteAllFor = null },
            onDelete = { item ->
                if (item.key is CategoryManageKey.Custom) viewModel.delete(item.key.id)
                confirmDeleteFor = null
                detailsKey = null
            },
            onDeleteAll = { item ->
                viewModel.deleteAllMessages(item)
                confirmDeleteAllFor = null
            },
        )
        return
    }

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
                containerColor = brandBlue(),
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.category_manage_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            DragReorderFlow(
                items = items,
                keyOf = { it.key.storageKey() },
                onReorder = { ordered -> viewModel.reorderItems(ordered) },
                modifier = Modifier.fillMaxWidth(),
            ) { item, dragging, handle ->
                CategoryManagePill(
                    item = item,
                    chosen = chosenKey == item.key.storageKey(),
                    dragging = dragging,
                    handle = handle,
                    onChoose = { chosenKey = item.key.storageKey() },
                    onDetails = {
                        chosenKey = item.key.storageKey()
                        detailsKey = item.key.storageKey()
                    },
                )
            }
            Spacer(Modifier.height(24.dp))
            // Relay Pro — the custom filter rules, below the
            // category pills they file into.
            CustomFiltersSection(
                rules = filterRules,
                customCategories = customCategories,
                isPro = isPro,
                onSave = viewModel::saveFilterRule,
                onSetEnabled = viewModel::setFilterRuleEnabled,
                onDelete = viewModel::deleteFilterRule,
            )
            Spacer(Modifier.height(80.dp))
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
    CategoryConfirmDialogs(
        confirmDeleteFor = confirmDeleteFor,
        confirmDeleteAllFor = confirmDeleteAllFor,
        onDismissDelete = { confirmDeleteFor = null },
        onDismissDeleteAll = { confirmDeleteAllFor = null },
        onDelete = { item ->
            if (item.key is CategoryManageKey.Custom) viewModel.delete(item.key.id)
            confirmDeleteFor = null
        },
        onDeleteAll = { item ->
            viewModel.deleteAllMessages(item)
            confirmDeleteAllFor = null
        },
    )
}

/**
 * One bordered category pill: menu drag handle, name, muted
 * bell, PRO pill for a custom category without Pro, and the
 * three dots that open the details editor. The chosen pill
 * fills with its colour (brand blue when it has none) and
 * reads white; an unchosen pill with a colour takes that
 * colour as its border and label.
 */
@Composable
private fun CategoryManagePill(
    item: CategoryManageItem,
    chosen: Boolean,
    dragging: Boolean,
    handle: Modifier,
    onChoose: () -> Unit,
    onDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isPro = rememberIsPro()
    val custom = item.key is CategoryManageKey.Custom
    val color = item.colorArgb?.let { Color(it) }
    val fill = if (chosen) color ?: brandBlue() else cs.surface
    val borderColor = when {
        chosen -> color ?: brandBlue()
        color != null -> color
        else -> cs.outline
    }
    val contentColor = when {
        chosen -> Color.White
        color != null -> color
        else -> cs.onSurface
    }
    val title = item.name ?: item.builtin?.let { categoryLabel(it) }.orEmpty()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .alpha(if (dragging) 0.85f else 1f)
            .clip(CircleShape)
            .background(fill)
            .border(1.5.dp, borderColor, CircleShape)
            .clickable(onClick = onChoose)
            .proDim(isPro || !custom)
            .padding(start = 6.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Box(
            modifier = handle.size(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_drag_bar),
                contentDescription = stringResource(R.string.category_drag_reorder),
                tint = contentColor.copy(alpha = 0.65f),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
        )
        if (item.muted) {
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Outlined.NotificationsOff,
                contentDescription = null,
                tint = contentColor.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
            )
        }
        if (custom && !isPro) {
            Spacer(Modifier.width(6.dp))
            ProPill()
        }
        IconButton(onClick = onDetails, modifier = Modifier.size(36.dp)) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert_tall),
                contentDescription = stringResource(R.string.category_details),
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** The delete-category and delete-all-messages confirmations. */
@Composable
private fun CategoryConfirmDialogs(
    confirmDeleteFor: CategoryManageItem?,
    confirmDeleteAllFor: CategoryManageItem?,
    onDismissDelete: () -> Unit,
    onDismissDeleteAll: () -> Unit,
    onDelete: (CategoryManageItem) -> Unit,
    onDeleteAll: (CategoryManageItem) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val deleteTarget = confirmDeleteFor
    if (deleteTarget != null && deleteTarget.key is CategoryManageKey.Custom) {
        RelayDialog(
            onDismissRequest = onDismissDelete,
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
                    onClick = { onDelete(deleteTarget) },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = onDismissDelete,
                )
            },
        )
    }
    val deleteAllTarget = confirmDeleteAllFor
    if (deleteAllTarget != null) {
        DeleteAllCustomCategoryConfirmDialog(
            categoryName = deleteAllTarget.name
                ?: deleteAllTarget.builtin?.let { categoryLabel(it) },
            onDismiss = onDismissDeleteAll,
            onConfirm = { onDeleteAll(deleteAllTarget) },
        )
    }
}
