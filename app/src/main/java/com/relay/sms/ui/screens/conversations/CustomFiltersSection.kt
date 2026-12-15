/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.NestedScreenPop
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.relayGroupColor
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue

/**
 * Relay Pro — custom filters on the Categories screen, as one
 * standalone box above every category (Kristin 2026-12-12), in
 * the same shape as the Details panel's Export PDF / encryption
 * rows: a rounded group surface, the funnel icon on a tonal
 * circle, the title and subtitle (with the PRO pill for free
 * users), and a chevron button on the right, split from the
 * box by a vertical divider.
 *
 * Tapping the box itself explains what filters do; tapping the
 * wide chevron area opens the full-screen filters manager.
 * Saving, editing, or switching a rule on or off is Pro.
 * Existing rules stay visible in the manager screen but are
 * disabled without Pro and stop filing; deleting them is the
 * only free action. The + still opens the new-filter editor
 * for free users so they can see and try it — only its Save
 * is disabled (Kristin 2026-12-15).
 */
@Composable
internal fun CustomFiltersSection(
    isPro: Boolean,
    onOpen: () -> Unit,
) {
    var explainOpen by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(relayGroupColor()),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .weight(1f)
                .clickable { explainOpen = true }
                .padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 8.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(cs.secondaryContainer),
            ) {
                Icon(
                    imageVector = Icons.Outlined.FilterList,
                    contentDescription = null,
                    tint = cs.onSecondaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.weight(1f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.custom_filters_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                        color = cs.onSurface,
                    )
                    if (!isPro) {
                        Spacer(Modifier.width(8.dp))
                        ProPill()
                    }
                }
                Text(
                    text = stringResource(R.string.custom_filters_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        // Divider sits well left of the chevron: the whole
        // 88dp-wide area to its right opens the manager, so
        // the tap target is much bigger than the arrow itself
        // (Kristin 2026-12-13).
        Box(
            modifier = Modifier
                .size(width = 1.dp, height = 24.dp)
                .background(cs.outlineVariant),
        )
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .width(88.dp)
                .height(72.dp)
                .clickable(onClick = onOpen),
        ) {
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = stringResource(R.string.custom_filters_configure),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }

    if (explainOpen) {
        CustomFiltersExplainDialog(onDismiss = { explainOpen = false })
    }
}

/**
 * Full-screen custom filters manager (Kristin 2026-12-13):
 * the old configuration popup was too small and jammed, so
 * rules get a proper screen — description, spacious rule
 * rows, a + in the bottom corner like Categories
 * (Kristin 2026-12-13) — and add/edit opens its own
 * full-screen editor. Existing rules stay visible but are
 * disabled without Pro (they stop filing and show switched
 * off); deleting is the only free action, and editing or
 * toggling prompts to upgrade. The + opens the editor for
 * everyone; without Pro its Save stays disabled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomFiltersScreen(
    rules: List<CustomFilterRule>,
    customCategories: List<CustomCategory>,
    isPro: Boolean,
    onBack: () -> Unit,
    onSave: (CustomFilterRule) -> Unit,
    onSetEnabled: (CustomFilterRule, Boolean) -> Unit,
    onDelete: (CustomFilterRule) -> Unit,
) {
    var editorFor by remember { mutableStateOf<CustomFilterRule?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleteFor by remember { mutableStateOf<CustomFilterRule?>(null) }
    var proExplainOpen by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    // The editor is nested state: back returns to the filters
    // list, not out of Categories altogether.
    BackHandler(enabled = creating || editorFor != null) {
        creating = false
        editorFor = null
    }

    // Retained so the editor still has content to shrink
    // away when it closes back to the list.
    var lastCreating by remember { mutableStateOf(false) }
    var lastEditorFor by remember { mutableStateOf<CustomFilterRule?>(null) }
    LaunchedEffect(creating, editorFor) {
        if (creating || editorFor != null) {
            lastCreating = creating
            lastEditorFor = editorFor
        }
    }
    // The list stays composed underneath; the editor pops
    // in over it from the centre (NestedScreenPop).
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.custom_filters_title)) },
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
                        // The editor opens for everyone so free
                        // users can see and try it; only Save is
                        // disabled without Pro, which the PRO
                        // pill here signals (Kristin 2026-12-15).
                        onClick = { creating = true },
                        modifier = Modifier.size(56.dp),
                        shape = FloatingActionButtonDefaults.shape,
                        containerColor = brandBlue(),
                        contentColor = onBrandBlue(),
                    ) {
                        Icon(
                            Icons.Outlined.Add,
                            contentDescription = stringResource(R.string.custom_filter_add),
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.custom_filters_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.custom_filters_explain_existing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
                if (rules.isEmpty()) {
                    Text(
                        text = stringResource(R.string.custom_filters_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
                for (rule in rules) {
                    FilterRuleRow(
                        rule = rule,
                        isPro = isPro,
                        customCategories = customCategories,
                        onEdit = {
                            if (isPro) editorFor = rule else proExplainOpen = true
                        },
                        onSetEnabled = { enabled ->
                            if (!isPro) {
                                proExplainOpen = true
                            } else {
                                onSetEnabled(rule, enabled)
                            }
                        },
                        onDelete = { deleteFor = rule },
                    )
                }
                // Clearance so the last rule can scroll clear of the +.
                Spacer(Modifier.height(88.dp))
            }
        }

        NestedScreenPop(visible = creating || editorFor != null) {
            FilterRuleEditorScreen(
                isPro = isPro,
                existing = when {
                    creating -> null
                    editorFor != null -> editorFor
                    lastCreating -> null
                    else -> lastEditorFor
                },
                customCategories = customCategories,
                onBack = {
                    creating = false
                    editorFor = null
                },
                onConfirm = { rule ->
                    onSave(rule)
                    creating = false
                    editorFor = null
                },
            )
        }
    }
    val deleteTarget = deleteFor
    if (deleteTarget != null) {
        RelayDialog(
            onDismissRequest = { deleteFor = null },
            title = stringResource(R.string.custom_filter_delete_title),
            content = {
                Text(
                    text = stringResource(R.string.custom_filter_delete_body),
                    style = RelayText.MessageBody,
                    color = cs.onSurface,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        onDelete(deleteTarget)
                        deleteFor = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { deleteFor = null },
                )
            },
        )
    }
    if (proExplainOpen) {
        ProExplainDialog(
            feature = ProFeature.CUSTOM_CATEGORIES,
            onDismiss = { proExplainOpen = false },
        )
    }
}

/**
 * What custom filters do, in plain words: the automatic filing,
 * the built-in smart-filter tabs staying free (organizing them
 * is Pro), and existing rules being kept but disabled without
 * Pro (delete-only).
 */
@Composable
private fun CustomFiltersExplainDialog(onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.custom_filters_title),
        content = {
            Text(
                text = stringResource(R.string.custom_filters_description),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.custom_filters_explain_builtin_free),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.custom_filters_explain_existing),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        },
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
            )
        },
    )
}

/**
 * One rule row, in the settings-row shape (Kristin 2026-12-13):
 * a short title ("Latest message") over a muted subtext
 * (Keyword "hu" → Promotional), with room to breathe — the old
 * one-line summary jammed against the switch and trash. The
 * switch and delete live in the three-dot bottom sheet; tapping
 * the row itself still opens the editor.
 */
@Composable
private fun FilterRuleRow(
    rule: CustomFilterRule,
    isPro: Boolean,
    customCategories: List<CustomCategory>,
    onEdit: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Without Pro every rule reads as off, whatever its stored
    // switch says — it files nothing until Pro returns.
    val effectiveEnabled = rule.enabled && isPro
    val (title, subtitle) = filterRuleTitleSubtitle(rule, customCategories)
    var actionsOpen by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(relayGroupColor())
            .clickable(onClick = onEdit)
            // The dots sit ~24dp from the right edge (6dp end
            // padding + the centered glyph inside its 40dp
            // button) — that side was already right; the text
            // inset matches it at 24dp start (Kristin 2026-12-14).
            .padding(start = 24.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                color = if (effectiveEnabled) cs.onSurface else cs.onSurfaceVariant,
            )
            Text(
                text = if (effectiveEnabled) {
                    subtitle
                } else {
                    stringResource(R.string.custom_filter_subtitle_off, subtitle)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        IconButton(
            onClick = { actionsOpen = true },
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert_tall),
                contentDescription = stringResource(R.string.custom_filter_actions),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }
    if (actionsOpen) {
        FilterRuleActionsSheet(
            title = title,
            isPro = isPro,
            effectiveEnabled = effectiveEnabled,
            onDismiss = { actionsOpen = false },
            onEdit = {
                actionsOpen = false
                onEdit()
            },
            onSetEnabled = { enabled ->
                actionsOpen = false
                onSetEnabled(enabled)
            },
            onDelete = {
                actionsOpen = false
                onDelete()
            },
        )
    }
}

/**
 * The three-dot menu as a bottom sheet, like the category
 * actions sheet: Edit, the on/off switch, Delete. Toggling and
 * editing are Pro (the caller prompts); deleting stays free.
 */
@Composable
private fun FilterRuleActionsSheet(
    title: String,
    isPro: Boolean,
    effectiveEnabled: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // The switch colours match RelaySwitchRow's: a light track
    // with a dark thumb in dark mode, the brand track in light.
    val surfaceLuma = 0.2126f * cs.surface.red + 0.7152f * cs.surface.green +
        0.0722f * cs.surface.blue
    val switchColors = SwitchDefaults.colors(
        checkedTrackColor = if (surfaceLuma < 0.5f) Color(0xFFE5EAFD) else cs.primary,
        checkedThumbColor = if (surfaceLuma < 0.5f) Color(0xFF001A40) else cs.onPrimary,
        checkedIconColor = if (surfaceLuma < 0.5f) Color(0xFFE5EAFD) else cs.primary,
    )
    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        Icons.Outlined.Edit,
                        contentDescription = null,
                        modifier = Modifier.proDim(isPro),
                    )
                },
                headlineContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.action_edit),
                            modifier = Modifier.proDim(isPro),
                        )
                        if (!isPro) {
                            ProPill(Modifier.padding(start = 8.dp))
                        }
                    }
                },
                modifier = Modifier.clickable(onClick = onEdit),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        Icons.Outlined.FilterList,
                        contentDescription = null,
                        modifier = Modifier.proDim(isPro),
                    )
                },
                headlineContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(
                                if (effectiveEnabled) {
                                    R.string.custom_filter_turn_off
                                } else {
                                    R.string.custom_filter_turn_on
                                },
                            ),
                            modifier = Modifier.proDim(isPro),
                        )
                        if (!isPro) {
                            ProPill(Modifier.padding(start = 8.dp))
                        }
                    }
                },
                trailingContent = {
                    Switch(
                        checked = effectiveEnabled,
                        onCheckedChange = { onSetEnabled(it) },
                        colors = switchColors,
                        modifier = Modifier.proDim(isPro),
                    )
                },
                modifier = Modifier.clickable { onSetEnabled(!effectiveEnabled) },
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
                        stringResource(R.string.action_delete),
                        color = cs.error,
                    )
                },
                modifier = Modifier.clickable(onClick = onDelete),
            )
        }
    }
}

/**
 * A rule as title over subtext, e.g. "Latest message" over
 * `Keyword "hu" → Promotional`. A desktop-authored name, when
 * present, becomes the title.
 */
@Composable
private fun filterRuleTitleSubtitle(
    rule: CustomFilterRule,
    customCategories: List<CustomCategory>,
): Pair<String, String> {
    val targetName = rule.targetBuiltin?.let { categoryLabel(it) }
        ?: customCategories.firstOrNull { it.id == rule.targetCustomId }?.name
        ?: stringResource(R.string.custom_filters_title)
    val (title, subtitle) = when (rule.matchType) {
        CustomFilterRule.MatchType.SENDER -> stringResource(
            R.string.custom_filter_match_sender,
        ) to stringResource(
            R.string.custom_filter_subtitle_sender,
            rule.matchValue,
            targetName,
        )
        CustomFilterRule.MatchType.KEYWORD -> stringResource(
            R.string.custom_filter_title_keyword,
        ) to stringResource(
            R.string.custom_filter_subtitle_keyword,
            rule.matchValue,
            targetName,
        )
        CustomFilterRule.MatchType.CATEGORY -> (
            MessageCategory.fromWireKey(rule.matchValue)?.let { categoryLabel(it) }
                ?: rule.matchValue
            ) to stringResource(
            R.string.custom_filter_subtitle_category,
            targetName,
        )
    }
    return (rule.name?.takeIf { it.isNotBlank() } ?: title) to subtitle
}

/**
 * One choice pill of the editor, at the category tab pills'
 * exact geometry (Kristin 2026-12-13): 48dp tall, 16dp side
 * padding, 24dp radius, labelLarge — width follows the label,
 * exactly like CategoryTabRow's pills. Grey when unchosen,
 * brand blue with white text when chosen.
 */
@Composable
private fun FilterChoicePill(
    label: String,
    chosen: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (chosen) brandBlue() else cs.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .semantics { selected = chosen }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (chosen) onBrandBlue() else cs.onSurface,
            maxLines = 1,
        )
    }
}

/**
 * The full-screen rule editor: match type (sender / keyword / category), the
 * value (text, or a built-in category for a category rule), and
 * the target category (built-ins plus the user's customs). Save
 * stays disabled until the value and target are both chosen —
 * and always without Pro, so free users can explore the editor
 * but not save from it (Kristin 2026-12-15).
 * Choices are pills and the value field is the search pill's
 * shape, so nothing on the screen is a rectangle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRuleEditorScreen(
    isPro: Boolean,
    existing: CustomFilterRule?,
    customCategories: List<CustomCategory>,
    onBack: () -> Unit,
    onConfirm: (CustomFilterRule) -> Unit,
) {
    var matchType by remember {
        mutableStateOf(existing?.matchType ?: CustomFilterRule.MatchType.SENDER)
    }
    var matchValue by remember {
        mutableStateOf(
            existing?.takeIf { it.matchType != CustomFilterRule.MatchType.CATEGORY }
                ?.matchValue.orEmpty(),
        )
    }
    var matchCategory by remember {
        mutableStateOf(
            existing?.takeIf { it.matchType == CustomFilterRule.MatchType.CATEGORY }
                ?.let { MessageCategory.fromWireKey(it.matchValue) },
        )
    }
    var targetBuiltin by remember { mutableStateOf(existing?.targetBuiltin) }
    var targetCustomId by remember { mutableStateOf(existing?.targetCustomId) }
    val valueValid = when (matchType) {
        CustomFilterRule.MatchType.CATEGORY -> matchCategory != null
        else -> matchValue.isNotBlank()
    }
    val targetValid = targetBuiltin != null || targetCustomId != null
    val cs = MaterialTheme.colorScheme

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (existing == null) {
                                R.string.custom_filter_new_title
                            } else {
                                R.string.custom_filter_edit_title
                            },
                        ),
                    )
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
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.custom_filter_match_label),
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (type in CustomFilterRule.MatchType.entries) {
                    FilterChoicePill(
                        label = stringResource(
                            when (type) {
                                CustomFilterRule.MatchType.SENDER ->
                                    R.string.custom_filter_match_sender
                                CustomFilterRule.MatchType.KEYWORD ->
                                    R.string.custom_filter_match_keyword
                                CustomFilterRule.MatchType.CATEGORY ->
                                    R.string.custom_filter_match_category
                            },
                        ),
                        chosen = matchType == type,
                        onClick = { matchType = type },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            if (matchType == CustomFilterRule.MatchType.CATEGORY) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (category in MessageCategory.entries) {
                        FilterChoicePill(
                            label = categoryLabel(category),
                            chosen = matchCategory == category,
                            onClick = { matchCategory = category },
                        )
                    }
                }
            } else {
                RelayTextField(
                    value = matchValue,
                    onValueChange = {
                        matchValue = it.take(CustomFilterRule.MAX_MATCH_VALUE_CHARS)
                    },
                    placeholder = stringResource(
                        if (matchType == CustomFilterRule.MatchType.SENDER) {
                            R.string.custom_filter_sender_hint
                        } else {
                            R.string.custom_filter_keyword_hint
                        },
                    ),
                    singleLine = true,
                    cornerRadius = 24.dp,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.custom_filter_move_to),
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (category in MessageCategory.entries) {
                    FilterChoicePill(
                        label = categoryLabel(category),
                        chosen = targetBuiltin == category,
                        onClick = {
                            targetBuiltin = category
                            targetCustomId = null
                        },
                    )
                }
                for (custom in customCategories) {
                    FilterChoicePill(
                        label = custom.name,
                        chosen = targetCustomId == custom.id,
                        onClick = {
                            targetCustomId = custom.id
                            targetBuiltin = null
                        },
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            if (!isPro) {
                Text(
                    text = stringResource(R.string.custom_filter_save_pro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
            }
            // Full-width screen action: 48dp primary, not the
            // 40dp popup pill.
            RelayPrimaryButton(
                text = stringResource(R.string.action_save),
                enabled = isPro && valueValid && targetValid,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onConfirm(
                        CustomFilterRule(
                            id = existing?.id ?: 0,
                            matchType = matchType,
                            matchValue = when (matchType) {
                                CustomFilterRule.MatchType.CATEGORY ->
                                    matchCategory?.wireKey.orEmpty()
                                else -> matchValue.trim()
                            },
                            targetBuiltin = targetBuiltin,
                            targetCustomId = targetCustomId,
                            enabled = existing?.enabled ?: true,
                            name = existing?.name,
                        ),
                    )
                },
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
