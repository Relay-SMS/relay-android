/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoDelete
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.settings.VerificationCodeRetention
import com.relay.sms.ui.components.NestedScreenPop
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayDestructivePillButton
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.components.RelaySearchField
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelaySwitchRow
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.settings.VerificationCodeRetentionSection
import com.relay.sms.ui.theme.BubbleColorPalette
import com.relay.sms.ui.theme.RelayText

/**
 * Categories overhaul — the full-screen category details editor
 * behind a pill's three dots: name, manual include chats,
 * manual exclude chats (each an Add chats button over the
 * current chats, picked on their own screen — never an inline
 * scrolling list), colour, only unread, include muted,
 * mute notifications, and every option the old category box
 * carried (mark all as read, delete all messages, delete after
 * 24 hours — or the verification-code retention for OTP).
 * Save applies the draft; Delete category sits below it
 * whole. Nothing here applies until Save, except the one-shot
 * actions (mark all read / delete all), which keep their old
 * immediate behaviour and confirmations.
 *
 * [gated] is any category — built-in or custom — on the Free
 * tier (organizing is Pro, Kristin 2026-12-14): the screen
 * opens to look around, but every organizing tap — name,
 * colour, include/exclude, only-unread, include-muted, Save,
 * Delete category — is dimmed and prompts to upgrade via
 * [onGatedTap] instead of changing anything. The actions that
 * stay Free keep working at full strength: mute (applied
 * immediately via [onToggleMute], since the gated Save never
 * runs), mark all read, delete all messages, the OTP
 * verification-code retention, and turning an already-enabled
 * delete-after-24-hours off.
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
    /** Free-tier mute: flips the stored mute immediately. */
    onToggleMute: () -> Unit = {},
    gated: Boolean = false,
    onGatedTap: () -> Unit = {},
    isPro: Boolean = true,
    onAutoDeleteProTap: () -> Unit = {},
    onGrandfatheredAutoDeleteOff: () -> Unit = {},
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
    // Which chat picker is open: true = include, false =
    // exclude, null = the editor itself.
    var pickerInclude by remember { mutableStateOf<Boolean?>(null) }
    // The picker is nested state: back returns to the editor,
    // not out of Categories altogether.
    BackHandler(enabled = pickerInclude != null) { pickerInclude = null }
    // Retained so the picker still has content to shrink
    // away when it closes back to the editor.
    var lastPicking by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(pickerInclude) {
        if (pickerInclude != null) lastPicking = pickerInclude
    }
    // The editor stays composed underneath; the picker pops
    // in over it from the centre (NestedScreenPop), so the
    // draft and scroll position survive the round trip.
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.category_details))
                            if (gated) {
                                Spacer(Modifier.width(8.dp))
                                ProPill()
                            }
                        }
                    },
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
                    .padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    val descriptionRes = item.descriptionRes
                    if (descriptionRes != null) {
                        Text(
                            text = stringResource(descriptionRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    // Same filled pill geometry as RelaySearchField
                    // (48dp high, 24dp corners, 16dp side padding),
                    // without the search icon. Organizing controls
                    // dim to 50% on Free; the Free actions below
                    // (mute, mark read, delete all, OTP retention)
                    // stay full strength.
                    Box(
                        modifier = gatedDim(gated),
                    ) {
                        RelayTextField(
                            value = name,
                            onValueChange = { name = it.take(CUSTOM_CATEGORY_NAME_MAX) },
                            singleLine = true,
                            readOnly = gated,
                            placeholder = stringResource(R.string.custom_category_name_hint),
                            cornerRadius = 24.dp,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        )
                        if (gated) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable(onClick = onGatedTap),
                            )
                        }
                    }
                    Column(
                        modifier = gatedDim(gated),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.custom_category_color),
                            style = RelayText.SectionHeader,
                            color = cs.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            ColorSwatch(
                                color = null,
                                selected = color == null,
                                contentDescription = stringResource(
                                    R.string.custom_category_no_color,
                                ),
                                onClick = { if (gated) onGatedTap() else color = null },
                            )
                            for (option in BubbleColorPalette.OPTIONS) {
                                ColorSwatch(
                                    color = option.color,
                                    selected = color == option.color,
                                    contentDescription = stringResource(option.nameRes),
                                    onClick = {
                                        if (gated) onGatedTap() else color = option.color
                                    },
                                )
                            }
                        }
                    }
                    CategoryChatSection(
                        title = stringResource(R.string.category_include_chats) +
                            " (${included.size})",
                        current = chats.filter { it.id in included },
                        onAdd = { if (gated) onGatedTap() else pickerInclude = true },
                        onRemove = { id ->
                            if (gated) onGatedTap() else included = included - id
                        },
                        modifier = gatedDim(gated),
                    )
                    CategoryChatSection(
                        title = stringResource(R.string.category_exclude_chats) +
                            " (${excluded.size})",
                        current = chats.filter { it.id in excluded },
                        onAdd = { if (gated) onGatedTap() else pickerInclude = false },
                        onRemove = { id ->
                            if (gated) onGatedTap() else excluded = excluded - id
                        },
                        modifier = gatedDim(gated),
                    )
                }
                // Option rows match Settings/Details exactly: one
                // RelaySettingsGroup (it carries its own 16dp side
                // inset), icon on a round badge, same spacing and
                // typography.
                RelaySettingsGroup {
                    item {
                        RelaySwitchRow(
                            icon = Icons.Outlined.MarkEmailUnread,
                            title = stringResource(R.string.category_only_unread),
                            subtitle = stringResource(R.string.category_only_unread_sub),
                            checked = onlyUnread,
                            showProPill = gated,
                            modifier = gatedDim(gated),
                            onCheckedChange = { if (gated) onGatedTap() else onlyUnread = it },
                        )
                    }
                    item {
                        RelaySwitchRow(
                            icon = Icons.Outlined.VolumeOff,
                            title = stringResource(R.string.category_include_muted),
                            subtitle = stringResource(R.string.category_include_muted_sub),
                            checked = includeMuted,
                            showProPill = gated,
                            modifier = gatedDim(gated),
                            onCheckedChange = { if (gated) onGatedTap() else includeMuted = it },
                        )
                    }
                    item {
                        // Mute stays Free on every category: on
                        // Free it flips the stored mute at once
                        // (the gated Save never runs); on Pro it
                        // rides the draft like the other options.
                        RelaySwitchRow(
                            icon = Icons.Outlined.NotificationsOff,
                            title = stringResource(R.string.category_mute_notifications),
                            subtitle = stringResource(
                                R.string.category_mute_notifications_sub,
                            ),
                            checked = muted,
                            onCheckedChange = {
                                muted = it
                                if (gated) onToggleMute()
                            },
                        )
                    }
                    // Mark all read stays Free on every category.
                    item(onClick = onMarkAllRead) {
                        RelaySettingRow(
                            icon = Icons.Outlined.MarkEmailRead,
                            title = stringResource(R.string.action_mark_all_read),
                        )
                    }
                    if (!item.isOtp) {
                        item {
                            CategoryAutoDeleteRow(
                                item = item,
                                checked = autoDelete,
                                gated = gated,
                                isPro = isPro,
                                onCheckedChange = { autoDelete = it },
                                onGatedTap = onGatedTap,
                                onAutoDeleteProTap = onAutoDeleteProTap,
                                onGrandfatheredAutoDeleteOff =
                                onGrandfatheredAutoDeleteOff,
                            )
                        }
                    }
                    // Delete all messages stays Free on every category.
                    if (!isClientMode && onDeleteAllRequested != null) {
                        item(onClick = onDeleteAllRequested) {
                            RelaySettingRow(
                                iconPainter = painterResource(R.drawable.ic_trash),
                                title = stringResource(R.string.category_menu_delete_all),
                                titleColor = cs.error,
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (item.isOtp) {
                        // OTP retention stays Free: a privacy
                        // deletion setting, not organizing.
                        VerificationCodeRetentionSection(
                            retention = retention,
                            onSetRetention = onSetRetention,
                        )
                    }
                    // No extra spacer: the outer column's 24dp
                    // section gap is the whole gap above Save
                    // (the old spacer + inner spacing stacked
                    // it to 48dp). Save is a full-width screen
                    // action, so it wears the 53dp primary, not
                    // the 40dp popup pill.
                    RelayPrimaryButton(
                        text = stringResource(R.string.action_save),
                        enabled = name.trim().isNotEmpty(),
                        onClick = {
                            if (gated) {
                                onGatedTap()
                                return@RelayPrimaryButton
                            }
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
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(gatedDim(gated)),
                    )
                    if (item.canDelete) {
                        // Full-length delete matches Save above:
                        // 53dp, 17sp Medium (Kristin 2026-12-25).
                        RelayDestructivePillButton(
                            text = stringResource(R.string.custom_category_delete),
                            onClick = { if (gated) onGatedTap() else onDeleteRequested() },
                            modifier = gatedDim(gated),
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
        NestedScreenPop(visible = pickerInclude != null) {
            val picking = pickerInclude ?: lastPicking
            if (picking != null) {
                CategoryChatPickerScreen(
                    title = stringResource(
                        if (picking) {
                            R.string.category_include_chats
                        } else {
                            R.string.category_exclude_chats
                        },
                    ),
                    chats = chats,
                    selected = if (picking) included else excluded,
                    onToggle = { id ->
                        if (picking) {
                            included = if (id in included) included - id else included + id
                            if (id in included) excluded = excluded - id
                        } else {
                            excluded = if (id in excluded) excluded - id else excluded + id
                            if (id in excluded) included = included - id
                        }
                    },
                    onBack = { pickerInclude = null },
                )
            }
        }
    }
}

/**
 * The 50% dim for organizing controls on Free (full strength on
 * Pro). A helper so the editor's many gated controls do not
 * each add a branch to its complexity.
 */
private fun gatedDim(gated: Boolean): Modifier =
    if (gated) Modifier.alpha(0.5f) else Modifier

/**
 * Delete-after-24h is Pro to enable (Kristin 2026-12-13).
 * Already enabled is grandfathered: full strength, keeps
 * purging, and turning it off is free — immediately, even on a
 * gated category whose Save prompts. Mark read, mute and
 * delete-all stay Free too.
 */
@Composable
private fun CategoryAutoDeleteRow(
    item: CategoryManageItem,
    checked: Boolean,
    gated: Boolean,
    isPro: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onGatedTap: () -> Unit,
    onAutoDeleteProTap: () -> Unit,
    onGrandfatheredAutoDeleteOff: () -> Unit,
) {
    val autoDeleteGated = !isPro && !item.autoDeleteEnabled
    RelaySwitchRow(
        icon = Icons.Outlined.AutoDelete,
        title = stringResource(R.string.category_menu_auto_delete_24h),
        checked = checked,
        showProPill = autoDeleteGated,
        modifier = if (autoDeleteGated) Modifier.alpha(0.5f) else Modifier,
        onCheckedChange = { enabled ->
            when {
                enabled && !isPro && !item.autoDeleteEnabled ->
                    onAutoDeleteProTap()
                gated && !enabled -> {
                    onCheckedChange(false)
                    onGrandfatheredAutoDeleteOff()
                }
                gated -> onGatedTap()
                else -> onCheckedChange(enabled)
            }
        },
    )
}

/**
 * One include/exclude section of the editor: its label, the
 * Add chats pill (opens the picker screen), and the current
 * chats below it, each with its trash at the far right. No
 * inline scrolling contact list lives here (Kristin
 * 2026-12-12) — picking happens on [CategoryChatPickerScreen].
 */
@Composable
private fun CategoryChatSection(
    title: String,
    current: List<CategoryChatRow>,
    onAdd: () -> Unit,
    onRemove: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = title,
            style = RelayText.SectionHeader,
            color = cs.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(CircleShape)
                .background(cs.surfaceContainerHigh)
                .clickable(onClick = onAdd)
                .padding(horizontal = 16.dp),
        ) {
            Icon(
                Icons.Outlined.Add,
                contentDescription = null,
                tint = cs.onSurface,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = stringResource(R.string.category_add_chats),
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurface,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        for (chat in current) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                RelayAvatar(label = chat.title, size = 48.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = chat.title,
                        style = RelayText.ConvoName,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = categoryChatSubtitle(chat)
                    if (subtitle != null) {
                        Spacer(Modifier.size(3.dp))
                        Text(
                            text = subtitle,
                            style = RelayText.Preview,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = { onRemove(chat.id) }) {
                    Icon(
                        painterResource(R.drawable.ic_trash),
                        contentDescription = stringResource(
                            R.string.category_remove_chat,
                        ),
                        tint = cs.error,
                    )
                }
            }
        }
    }
}

/** The unread/muted line under a chat's name, when either applies. */
@Composable
private fun categoryChatSubtitle(chat: CategoryChatRow): String? {
    val parts = mutableListOf<String>()
    if (chat.unreadCount > 0) {
        parts += stringResource(R.string.category_chat_unread, chat.unreadCount)
    }
    if (chat.muted) {
        parts += stringResource(R.string.category_chat_muted)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * The include/exclude chat picker: its own screen in the
 * create-group shape — a search pill over the contact-style
 * rows (48dp avatar, name over its unread/muted line), each
 * with a bordered selection circle at the right that fills
 * with the check disc when chosen. Tapping a row toggles it in
 * the editor's draft; Continue (or back) returns to the editor,
 * where Save still applies the whole draft.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryChatPickerScreen(
    title: String,
    chats: List<CategoryChatRow>,
    selected: Set<Long>,
    onToggle: (Long) -> Unit,
    onBack: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val visibleChats = chats.filter {
        query.isBlank() || it.title.contains(query.trim(), ignoreCase = true)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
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
                .imePadding(),
        ) {
            RelaySearchField(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.category_search_chats),
                onClear = { query = "" },
                clearContentDescription = stringResource(R.string.action_close),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
            if (visibleChats.isEmpty()) {
                Text(
                    text = stringResource(R.string.category_no_chats_found),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(visibleChats, key = { it.id }) { chat ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(chat.id) }
                            .height(72.dp)
                            .padding(horizontal = 16.dp),
                    ) {
                        RelayAvatar(label = chat.title, size = 48.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = chat.title,
                                style = RelayText.ConvoName,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitle = categoryChatSubtitle(chat)
                            if (subtitle != null) {
                                Spacer(Modifier.size(3.dp))
                                Text(
                                    text = subtitle,
                                    style = RelayText.Preview,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        CategorySelectionCircle(selected = chat.id in selected)
                    }
                }
            }
            RelayPrimaryButton(
                text = stringResource(R.string.action_continue),
                onClick = onBack,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

/**
 * The picker's selection circle, matching create-group picking:
 * a 24dp bordered ring when unchosen, the check-mark disc when
 * chosen (white disc in dark mode, brand primary in light, so
 * the check cutout reads either way). Display-only — the row
 * tap toggles it.
 */
@Composable
private fun CategorySelectionCircle(selected: Boolean) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier.size(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            val surfaceLuma = 0.2126f * cs.surface.red +
                0.7152f * cs.surface.green + 0.0722f * cs.surface.blue
            Icon(
                painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                tint = if (surfaceLuma < 0.5f) Color.White else cs.primary,
                modifier = Modifier.size(24.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .border(2.dp, cs.onSurfaceVariant, CircleShape),
            )
        }
    }
}
