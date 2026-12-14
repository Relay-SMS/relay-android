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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.DragReorderFlow
import com.relay.sms.ui.components.NestedScreenPop
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.screens.license.ProExplainDialog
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
 * category. Above every category sits the standalone Custom
 * filters box: tapping it explains the filters, its wide
 * chevron area opens the full-screen filters manager.
 * Reached from the tab row's "+" circle and from Settings.
 * Free users can open it and look around (Kristin 2026-12-13,
 * like linked devices): organizing ANY category — built-in or
 * custom — is Pro (Kristin 2026-12-14), so every row is dimmed
 * with the PRO pill and creating, editing, reordering or
 * deleting prompts to upgrade. The built-in tabs themselves
 * stay Free, as do mute, mark all read, delete all messages
 * and the OTP retention inside the details.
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
    var proExplainOpen by remember { mutableStateOf(false) }
    var autoDeleteProOpen by remember { mutableStateOf(false) }
    var filtersOpen by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    // Details and the filters manager are nested state inside
    // this one nav destination, not destinations of their own:
    // without this, system back / the swipe gesture pops the
    // whole Categories route to the conversation list instead
    // of stepping back to Categories (Kristin 2026-12-13).
    // Deeper levels (chat picker, filter editor) register
    // their own handlers after this one, so they win first.
    BackHandler(enabled = filtersOpen || detailsKey != null) {
        if (filtersOpen) filtersOpen = false else detailsKey = null
    }
    val detailsItem = items.firstOrNull { it.key.storageKey() == detailsKey }
    // Retained so the details screen still has content to
    // shrink away when it closes — or when its category is
    // deleted from inside it and leaves the list first.
    var lastDetailsItem by remember { mutableStateOf<CategoryManageItem?>(null) }
    LaunchedEffect(detailsItem) {
        if (detailsItem != null) lastDetailsItem = detailsItem
    }
    // The list stays composed underneath; the nested screens
    // pop in over it from the centre (NestedScreenPop).
    Box(modifier = Modifier.fillMaxSize()) {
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
                Box {
                    FloatingActionButton(
                        // Creating is the Pro action: free users get
                        // the upgrade prompt, not the create dialog.
                        onClick = {
                            if (isPro) createOpen = true else proExplainOpen = true
                        },
                        modifier = Modifier.size(56.dp).proDim(isPro),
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
                    if (!isPro) {
                        ProPill(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 6.dp, y = (-4).dp),
                        )
                    }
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
                // Relay Pro — the standalone Custom filters box,
                // above all the categories it files into.
                CustomFiltersSection(
                    isPro = isPro,
                    onOpen = { filtersOpen = true },
                )
                Spacer(Modifier.height(16.dp))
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
                        onGatedDrag = { proExplainOpen = true },
                        onChoose = { chosenKey = item.key.storageKey() },
                        onDetails = {
                            chosenKey = item.key.storageKey()
                            detailsKey = item.key.storageKey()
                        },
                    )
                }
                Spacer(Modifier.height(80.dp))
            }
        }

        NestedScreenPop(visible = filtersOpen) {
            CustomFiltersScreen(
                rules = filterRules,
                customCategories = customCategories,
                isPro = isPro,
                onBack = { filtersOpen = false },
                onSave = viewModel::saveFilterRule,
                onSetEnabled = viewModel::setFilterRuleEnabled,
                onDelete = viewModel::deleteFilterRule,
            )
        }
        NestedScreenPop(visible = detailsKey != null) {
            val shownItem = detailsItem ?: lastDetailsItem
            if (shownItem != null) {
                CategoryDetailsScreen(
                    item = shownItem,
                    chats = chats,
                    includedIds = includedByKey[shownItem.key.storageKey()].orEmpty(),
                    retention = retention,
                    isClientMode = isClientMode,
                    onBack = { detailsKey = null },
                    onSave = { draft ->
                        viewModel.saveDetails(shownItem, draft)
                        detailsKey = null
                    },
                    onMarkAllRead = { viewModel.markAllRead(shownItem) },
                    onDeleteAllRequested = if (isClientMode) {
                        null
                    } else {
                        { confirmDeleteAllFor = shownItem }
                    },
                    onDeleteRequested = { confirmDeleteFor = shownItem },
                    onSetRetention = viewModel::setVerificationCodeRetention,
                    // Mute applies immediately on Free (it is not
                    // organizing and the gated Save never runs).
                    onToggleMute = { viewModel.toggleMute(shownItem) },
                    // Every category's details are look-only for
                    // organizing on Free (built-in or custom);
                    // organizing taps prompt to upgrade, while
                    // mute / mark read / delete all / OTP
                    // retention stay usable.
                    gated = !isPro,
                    onGatedTap = { proExplainOpen = true },
                    isPro = isPro,
                    onAutoDeleteProTap = { autoDeleteProOpen = true },
                    onGrandfatheredAutoDeleteOff = {
                        viewModel.toggleAutoDelete(shownItem)
                    },
                )
            }
        }
    }

    if (proExplainOpen) {
        ProExplainDialog(
            feature = ProFeature.CUSTOM_CATEGORIES,
            onDismiss = { proExplainOpen = false },
        )
    }
    if (autoDeleteProOpen) {
        ProExplainDialog(
            feature = ProFeature.AUTO_DELETE_24H,
            onDismiss = { autoDeleteProOpen = false },
        )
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
            detailsKey = null
        },
        onDeleteAll = { item ->
            viewModel.deleteAllMessages(item)
            confirmDeleteAllFor = null
        },
    )
}

/**
 * One category row, exactly Kristin's mockup (categories.jpg,
 * 2026-12-12): a full-width bordered rounded row — menu drag
 * handle left, the category name in its own inner pill (grey,
 * or the category colour), muted bell / PRO pill, three dots
 * right opening the details editor. While dragging (and for
 * the chosen row) the row fills with the group surface and the
 * border drops, like the mockup's Promotional row.
 */
@Composable
private fun CategoryManagePill(
    item: CategoryManageItem,
    chosen: Boolean,
    dragging: Boolean,
    handle: Modifier,
    onGatedDrag: () -> Unit,
    onChoose: () -> Unit,
    onDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isPro = rememberIsPro()
    val color = item.colorArgb?.let { Color(it) }
    val filled = dragging || chosen
    val title = item.name ?: item.builtin?.let { categoryLabel(it) }.orEmpty()
    // Organizing is Pro for built-ins and customs alike (Kristin
    // 2026-12-14): every row is gated on Free. Gated rows dim to
    // 50%, but the PRO pill itself stays full brand blue — so
    // the dim lands on the row's contents, not on the whole row
    // (which washed the pill's colour out).
    val contentDim = if (!isPro) Modifier.alpha(0.5f) else Modifier
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (filled) cs.surfaceContainerHigh else Color.Transparent)
            .then(
                if (filled) {
                    Modifier
                } else {
                    Modifier.border(1.5.dp, cs.outlineVariant, RoundedCornerShape(24.dp))
                },
            )
            .clickable(onClick = onChoose)
            .padding(start = 10.dp, end = 6.dp),
    ) {
        Box(
            // Reordering any category is organizing: for free
            // users the handle prompts instead of dragging. The
            // row tap and three dots still open it to look around.
            modifier = if (!isPro) {
                Modifier.size(40.dp).clickable(onClick = onGatedDrag)
            } else {
                handle.size(40.dp)
            }.then(contentDim),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_drag_bar),
                contentDescription = stringResource(R.string.category_drag_reorder),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(color ?: if (filled) cs.surface else cs.surfaceContainerHigh)
                .then(contentDim)
                .padding(horizontal = 16.dp, vertical = 9.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = if (color != null) Color.White else cs.onSurface,
                maxLines = 1,
            )
        }
        if (item.muted) {
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Outlined.NotificationsOff,
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(16.dp).then(contentDim),
            )
        }
        if (!isPro) {
            Spacer(Modifier.width(8.dp))
            ProPill()
        }
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = onDetails,
            modifier = Modifier.size(40.dp).then(contentDim),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert_tall),
                contentDescription = stringResource(R.string.category_details),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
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
