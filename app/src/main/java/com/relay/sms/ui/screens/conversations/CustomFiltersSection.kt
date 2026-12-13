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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.relayGroupColor
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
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
 * Authoring (add / edit / switch on) is Pro — the explain dialog
 * for free users — while existing rules stay visible in the
 * manager screen, keep filing, and can be switched off or
 * deleted without Pro.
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
 * rows, add at the foot — and add/edit opens its own
 * full-screen editor. Existing rules stay visible, keep
 * filing, and can be switched off or deleted without Pro;
 * authoring prompts to upgrade.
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

    if (creating || editorFor != null) {
        FilterRuleEditorScreen(
            existing = editorFor,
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
        return
    }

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
                    customCategories = customCategories,
                    onEdit = {
                        if (isPro) editorFor = rule else proExplainOpen = true
                    },
                    onSetEnabled = { enabled ->
                        if (enabled && !isPro) {
                            proExplainOpen = true
                        } else {
                            onSetEnabled(rule, enabled)
                        }
                    },
                    onDelete = { deleteFor = rule },
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(CircleShape)
                    .background(cs.surfaceContainerHigh)
                    .alpha(if (isPro) 1f else 0.5f)
                    .clickable {
                        if (isPro) creating = true else proExplainOpen = true
                    }
                    .padding(horizontal = 16.dp),
            ) {
                Icon(
                    Icons.Outlined.Add,
                    contentDescription = null,
                    tint = cs.onSurface,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.custom_filter_add),
                    style = MaterialTheme.typography.bodyLarge,
                    color = cs.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                )
                if (!isPro) ProPill()
            }
            Spacer(Modifier.height(24.dp))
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
 * the built-in filtering staying free, and existing rules
 * keeping working without Pro.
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

/** One rule row: its summary, the on/off switch, and delete. */
@Composable
private fun FilterRuleRow(
    rule: CustomFilterRule,
    customCategories: List<CustomCategory>,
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(relayGroupColor())
            .padding(start = 16.dp, end = 4.dp),
    ) {
        Text(
            text = filterRuleSummary(rule, customCategories),
            style = MaterialTheme.typography.bodyLarge,
            color = if (rule.enabled) cs.onSurface else cs.onSurfaceVariant,
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onEdit)
                .padding(vertical = 12.dp),
        )
        Switch(
            checked = rule.enabled,
            onCheckedChange = onSetEnabled,
            colors = switchColors,
        )
        IconButton(onClick = onDelete) {
            Icon(
                painterResource(R.drawable.ic_trash),
                contentDescription = stringResource(R.string.action_delete),
                tint = cs.error,
            )
        }
    }
}

/** The one-line summary of a rule, e.g. `Sender contains "555" → Deals`. */
@Composable
private fun filterRuleSummary(
    rule: CustomFilterRule,
    customCategories: List<CustomCategory>,
): String {
    val targetName = rule.targetBuiltin?.let { categoryLabel(it) }
        ?: customCategories.firstOrNull { it.id == rule.targetCustomId }?.name
        ?: stringResource(R.string.custom_filters_title)
    val summary = when (rule.matchType) {
        CustomFilterRule.MatchType.SENDER -> stringResource(
            R.string.custom_filter_summary_sender,
            rule.matchValue,
            targetName,
        )
        CustomFilterRule.MatchType.KEYWORD -> stringResource(
            R.string.custom_filter_summary_keyword,
            rule.matchValue,
            targetName,
        )
        CustomFilterRule.MatchType.CATEGORY -> stringResource(
            R.string.custom_filter_summary_category,
            MessageCategory.fromWireKey(rule.matchValue)?.let { categoryLabel(it) }
                ?: rule.matchValue,
            targetName,
        )
    }
    // A desktop-authored rule may carry a name; it leads the row.
    return rule.name?.takeIf { it.isNotBlank() }?.let { "$it — $summary" } ?: summary
}

/**
 * One choice pill of the editor, in the category pills' shape:
 * fully rounded, grey when unchosen, brand blue with white text
 * when chosen — never a bordered rectangle.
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
            .clip(CircleShape)
            .background(if (chosen) brandBlue() else cs.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .semantics { selected = chosen }
            .padding(horizontal = 16.dp, vertical = 9.dp),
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
 * stays disabled until the value and target are both chosen.
 * Choices are pills and the value field is the search pill's
 * shape, so nothing on the screen is a rectangle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRuleEditorScreen(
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
            RelayPillButton(
                text = stringResource(R.string.action_save),
                enabled = valueValid && targetValid,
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
