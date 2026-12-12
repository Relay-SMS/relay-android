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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.theme.RelayText

/**
 * Relay Pro — the custom filters section at the foot of the
 * Categories screen: the user's rules in creation order (first
 * match wins), each with its on/off switch, tap-to-edit, and
 * delete. Authoring (add / edit / switch on) is Pro — dimmed
 * with the PRO pill and the explain dialog for free users —
 * while existing rules stay visible, keep filing, and can be
 * switched off or deleted without Pro.
 */
@Composable
internal fun CustomFiltersSection(
    rules: List<CustomFilterRule>,
    customCategories: List<CustomCategory>,
    isPro: Boolean,
    onSave: (CustomFilterRule) -> Unit,
    onSetEnabled: (CustomFilterRule, Boolean) -> Unit,
    onDelete: (CustomFilterRule) -> Unit,
) {
    var editorFor by remember { mutableStateOf<CustomFilterRule?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleteFor by remember { mutableStateOf<CustomFilterRule?>(null) }
    var explainOpen by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val surfaceLuma = 0.2126f * cs.surface.red + 0.7152f * cs.surface.green +
        0.0722f * cs.surface.blue
    val gray = if (surfaceLuma < 0.5f) cs.surfaceContainerHigh else cs.surfaceContainer

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(gray)
            .padding(vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.custom_filters_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (!isPro) ProPill()
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.custom_filters_description),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
        for (rule in rules) {
            FilterRuleRow(
                rule = rule,
                customCategories = customCategories,
                onEdit = { if (isPro) editorFor = rule else explainOpen = true },
                onSetEnabled = { enabled ->
                    if (enabled && !isPro) {
                        explainOpen = true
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
                .alpha(if (isPro) 1f else 0.5f)
                .clickable { if (isPro) creating = true else explainOpen = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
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
                    .padding(start = 16.dp),
            )
            if (!isPro) ProPill()
        }
    }

    if (creating || editorFor != null) {
        FilterRuleEditorDialog(
            existing = editorFor,
            customCategories = customCategories,
            onDismiss = {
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
    if (explainOpen) {
        ProExplainDialog(
            feature = ProFeature.CUSTOM_CATEGORIES,
            onDismiss = { explainOpen = false },
        )
    }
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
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
        Switch(checked = rule.enabled, onCheckedChange = onSetEnabled)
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
 * The rule editor: match type (sender / keyword / category), the
 * value (text, or a built-in category for a category rule), and
 * the target category (built-ins plus the user's customs). Save
 * stays disabled until the value and target are both chosen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRuleEditorDialog(
    existing: CustomFilterRule?,
    customCategories: List<CustomCategory>,
    onDismiss: () -> Unit,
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

    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(
            if (existing == null) {
                R.string.custom_filter_new_title
            } else {
                R.string.custom_filter_edit_title
            },
        ),
        content = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (type in CustomFilterRule.MatchType.entries) {
                    FilterChip(
                        selected = matchType == type,
                        onClick = { matchType = type },
                        label = {
                            Text(
                                stringResource(
                                    when (type) {
                                        CustomFilterRule.MatchType.SENDER ->
                                            R.string.custom_filter_match_sender
                                        CustomFilterRule.MatchType.KEYWORD ->
                                            R.string.custom_filter_match_keyword
                                        CustomFilterRule.MatchType.CATEGORY ->
                                            R.string.custom_filter_match_category
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            if (matchType == CustomFilterRule.MatchType.CATEGORY) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (category in MessageCategory.entries) {
                        FilterChip(
                            selected = matchCategory == category,
                            onClick = { matchCategory = category },
                            label = { Text(categoryLabel(category)) },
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
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.custom_filter_move_to),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (category in MessageCategory.entries) {
                    FilterChip(
                        selected = targetBuiltin == category,
                        onClick = {
                            targetBuiltin = category
                            targetCustomId = null
                        },
                        label = { Text(categoryLabel(category)) },
                    )
                }
                for (custom in customCategories) {
                    FilterChip(
                        selected = targetCustomId == custom.id,
                        onClick = {
                            targetCustomId = custom.id
                            targetBuiltin = null
                        },
                        label = { Text(custom.name) },
                    )
                }
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_save),
                enabled = valueValid && targetValid,
                confirm = true,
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
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
            )
        },
    )
}
