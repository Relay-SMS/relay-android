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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Label
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayEmptyState
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.theme.RelayText

/**
 * Round 64 — the categories management screen: the user's custom
 * categories in their order. Tapping a row renames it (dialog with
 * the name + colour palette); the up/down arrows reorder it; the
 * trash icon deletes it (confirm dialog — the conversations are
 * kept, they only lose the category). The + button creates one.
 * Reached from the tab row's "Manage" pill and from Settings →
 * Appearance, both gate-checked (paid-gate hook point 3) before
 * navigating here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomCategoriesScreen(
    onBack: () -> Unit,
    viewModel: CustomCategoriesViewModel = hiltViewModel(),
) {
    val categories by viewModel.categories.collectAsStateWithLifecycle()
    var createOpen by remember { mutableStateOf(false) }
    var renameFor by remember { mutableStateOf<CustomCategory?>(null) }
    var confirmDeleteFor by remember { mutableStateOf<CustomCategory?>(null) }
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
        if (categories.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                verticalArrangement = Arrangement.Center,
            ) {
                RelayEmptyState(
                    icon = Icons.Outlined.Label,
                    headline = stringResource(R.string.custom_categories_empty),
                    body = stringResource(R.string.custom_categories_empty_body),
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
                items(categories, key = { it.id }) { category ->
                    CustomCategoryRow(
                        category = category,
                        isFirst = category == categories.first(),
                        isLast = category == categories.last(),
                        onRename = { renameFor = category },
                        onMoveUp = { viewModel.move(category.id, -1) },
                        onMoveDown = { viewModel.move(category.id, 1) },
                        onDelete = { confirmDeleteFor = category },
                    )
                }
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
        CustomCategoryEditDialog(
            currentName = renameTarget.name,
            currentColorArgb = renameTarget.colorArgb,
            onDismiss = { renameFor = null },
            onConfirm = { name, colorArgb ->
                viewModel.rename(renameTarget.id, name, colorArgb)
                renameFor = null
            },
        )
    }
    val deleteTarget = confirmDeleteFor
    if (deleteTarget != null) {
        RelayDialog(
            onDismissRequest = { confirmDeleteFor = null },
            title = stringResource(R.string.custom_category_delete_title),
            content = {
                Text(
                    text = stringResource(
                        R.string.custom_category_delete_body,
                        deleteTarget.name,
                    ),
                    style = RelayText.MessageBody,
                    color = cs.onSurface,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        viewModel.delete(deleteTarget.id)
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
}

/**
 * Round 64 — one row of the management screen: the colour dot (when
 * set), the name, up/down reorder arrows (disabled at the ends) and
 * the delete button. Tapping the row renames.
 */
@Composable
private fun CustomCategoryRow(
    category: CustomCategory,
    isFirst: Boolean,
    isLast: Boolean,
    onRename: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    ListItem(
        leadingContent = {
            // A cross-module public property does not smart-cast:
            // capture it in a local first.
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onMoveUp, enabled = !isFirst) {
                    Icon(
                        Icons.Outlined.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.custom_category_move_up),
                    )
                }
                IconButton(onClick = onMoveDown, enabled = !isLast) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.custom_category_move_down),
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        painterResource(R.drawable.ic_trash),
                        contentDescription = stringResource(R.string.custom_category_delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onRename),
    )
}
