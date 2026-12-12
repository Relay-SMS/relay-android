/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoDelete
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.settings.VerificationCodeRetention
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.screens.settings.VerificationCodeRetentionSection
import com.relay.sms.ui.theme.BubbleColorPalette

/**
 * Categories overhaul — the full-screen category details editor
 * behind a pill's three dots: name, manual include chats,
 * manual exclude chats, colour, only unread, include muted,
 * mute notifications, and every option the old category box
 * carried (mark all as read, delete all messages, delete after
 * 24 hours — or the verification-code retention for OTP).
 * Delete category sits at the bottom; Save applies the draft
 * whole. Nothing here applies until Save, except the one-shot
 * actions (mark all read / delete all), which keep their old
 * immediate behaviour and confirmations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryDetailsScreen(
    item: CategoryManageItem,
    chats: List<CategoryChatRow>,
    includedIds: Set<Long>,
    retention: VerificationCodeRetention,
    isClientMode: Boolean,
    onBack: () -> Unit,
    onSave: (CategoryDetailsDraft) -> Unit,
    onMarkAllRead: () -> Unit,
    onDeleteAllRequested: (() -> Unit)?,
    onDeleteRequested: () -> Unit,
    onSetRetention: (VerificationCodeRetention) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val defaultName = item.builtin?.let { categoryLabel(it) }
    var name by remember(item.key.storageKey()) {
        mutableStateOf(item.name ?: defaultName.orEmpty())
    }
    var color by remember(item.key.storageKey()) {
        mutableStateOf(item.colorArgb?.let { Color(it) })
    }
    var included by remember(item.key.storageKey()) { mutableStateOf(includedIds) }
    var excluded by remember(item.key.storageKey()) {
        mutableStateOf(item.excludedConversationIds)
    }
    var onlyUnread by remember(item.key.storageKey()) { mutableStateOf(item.onlyUnread) }
    var includeMuted by remember(item.key.storageKey()) {
        mutableStateOf(item.includeMuted)
    }
    var muted by remember(item.key.storageKey()) { mutableStateOf(item.muted) }
    var autoDelete by remember(item.key.storageKey()) {
        mutableStateOf(item.autoDeleteEnabled)
    }
    var query by remember { mutableStateOf("") }
    val visibleChats = chats.filter {
        query.isBlank() || it.title.contains(query.trim(), ignoreCase = true)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.category_details)) },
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
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val descriptionRes = item.descriptionRes
            if (descriptionRes != null) {
                Text(
                    text = stringResource(descriptionRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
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
                color = cs.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ColorSwatch(
                    color = null,
                    selected = color == null,
                    contentDescription = stringResource(R.string.custom_category_no_color),
                    onClick = { color = null },
                )
                for (option in BubbleColorPalette.OPTIONS) {
                    ColorSwatch(
                        color = option.color,
                        selected = color == option.color,
                        contentDescription = stringResource(option.nameRes),
                        onClick = { color = option.color },
                    )
                }
            }
            RelayTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = stringResource(R.string.category_search_chats),
                modifier = Modifier.fillMaxWidth(),
            )
            ChatCheckSection(
                title = stringResource(R.string.category_include_chats) +
                    " (${included.size})",
                chats = visibleChats,
                checked = included,
                onToggle = { id ->
                    included = if (id in included) included - id else included + id
                    if (id in included) excluded = excluded - id
                },
            )
            ChatCheckSection(
                title = stringResource(R.string.category_exclude_chats) +
                    " (${excluded.size})",
                chats = visibleChats,
                checked = excluded,
                onToggle = { id ->
                    excluded = if (id in excluded) excluded - id else excluded + id
                    if (id in excluded) included = included - id
                },
            )
            DetailSwitchRow(
                title = stringResource(R.string.category_only_unread),
                subtitle = stringResource(R.string.category_only_unread_sub),
                checked = onlyUnread,
                onToggle = { onlyUnread = !onlyUnread },
            )
            DetailSwitchRow(
                title = stringResource(R.string.category_include_muted),
                subtitle = stringResource(R.string.category_include_muted_sub),
                checked = includeMuted,
                onToggle = { includeMuted = !includeMuted },
            )
            DetailSwitchRow(
                title = stringResource(R.string.category_mute_notifications),
                subtitle = stringResource(R.string.category_mute_notifications_sub),
                checked = muted,
                onToggle = { muted = !muted },
            )
            DetailActionRow(
                icon = Icons.Outlined.MarkEmailRead,
                label = stringResource(R.string.action_mark_all_read),
                onClick = onMarkAllRead,
            )
            if (item.isOtp) {
                VerificationCodeRetentionSection(
                    retention = retention,
                    onSetRetention = onSetRetention,
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { autoDelete = !autoDelete }
                        .padding(vertical = 8.dp),
                ) {
                    Icon(
                        Icons.Outlined.AutoDelete,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = stringResource(R.string.category_menu_auto_delete_24h),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 16.dp),
                    )
                    Switch(
                        checked = autoDelete,
                        onCheckedChange = { autoDelete = it },
                    )
                }
            }
            if (!isClientMode && onDeleteAllRequested != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onDeleteAllRequested)
                        .padding(vertical = 8.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_trash),
                        contentDescription = null,
                        tint = cs.error,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = stringResource(R.string.category_menu_delete_all),
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.error,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            if (item.canDelete) {
                RelayDestructiveButton(
                    text = stringResource(R.string.custom_category_delete),
                    onClick = onDeleteRequested,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    text = stringResource(R.string.category_builtin_no_delete),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
            RelayPillButton(
                text = stringResource(R.string.action_save),
                enabled = name.trim().isNotEmpty(),
                onClick = {
                    onSave(
                        CategoryDetailsDraft(
                            name = name,
                            defaultName = defaultName,
                            colorArgb = color?.toArgb(),
                            includedIds = included,
                            excludedIds = excluded,
                            onlyUnread = onlyUnread,
                            includeMuted = includeMuted,
                            muted = muted,
                            autoDeleteEnabled = autoDelete,
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ChatCheckSection(
    title: String,
    chats: List<CategoryChatRow>,
    checked: Set<Long>,
    onToggle: (Long) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurfaceVariant,
        )
        // A bounded window: the whole conversation list twice
        // would bury the switches below it.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            for (chat in chats) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggle(chat.id) }
                        .padding(vertical = 4.dp),
                ) {
                    Checkbox(
                        checked = chat.id in checked,
                        onCheckedChange = { onToggle(chat.id) },
                    )
                    Text(
                        text = chat.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (chat.unreadCount > 0) {
                        Text(
                            text = stringResource(
                                R.string.category_chat_unread,
                                chat.unreadCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    if (chat.muted) {
                        Text(
                            text = stringResource(R.string.category_chat_muted),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = { onToggle() })
    }
}

@Composable
private fun DetailActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 16.dp),
        )
    }
}
