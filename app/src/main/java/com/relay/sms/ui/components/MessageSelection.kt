/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.theme.RelayText

/**
 * Multi-select in a thread (Kristin 2026-12-26): long-press a
 * bubble, tap Select, and every bubble gets the same selection
 * circle the new-group picker uses — a 24dp ring when unselected,
 * Kristin's check-mark disc when selected. The disc is tinted
 * from the surface luminance: dark mode gets a WHITE disc, so
 * the check cutout shows the dark background through it; light
 * mode flips to a BRAND-PRIMARY disc, so the cutout shows the
 * light background as a white check. Display-only — the row tap
 * toggles it.
 */
@Composable
fun SelectionCircle(selected: Boolean, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier.size(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            val surface = cs.surface
            val surfaceLuma = 0.2126f * surface.red + 0.7152f * surface.green +
                0.0722f * surface.blue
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

/** Toggle [id] in a selection set — pure, so the rule is testable. */
internal fun toggledSelection(selected: Set<Long>, id: Long): Set<Long> =
    if (id in selected) selected - id else selected + id

/**
 * The clipboard text for a multi-copy: the selected messages'
 * bodies in chronological order, blank bodies (media-only
 * bubbles) skipped, separated by a blank line. Null when
 * nothing selected carries text — Copy disables then.
 */
internal fun selectionCopyText(messages: List<Message>): String? =
    messages.map { it.body.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n\n")
        .takeIf { it.isNotEmpty() }

/**
 * The little bottom menu shown while multi-select is on: close,
 * the selected count, then Copy / Forward / Delete. It replaces
 * the composer, so the actions sit where the thumb already is
 * and no draft can be sent mid-selection.
 */
@Composable
fun MessageSelectionBar(
    selectedCount: Int,
    copyEnabled: Boolean,
    onClose: () -> Unit,
    onCopy: () -> Unit,
    onForward: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.action_cancel),
            )
        }
        Text(
            text = pluralStringResource(
                R.plurals.conversations_selection_count,
                selectedCount,
                selectedCount,
            ),
            style = RelayText.ConvoName,
            color = cs.onSurface,
        )
        Spacer(Modifier.weight(1f))
        SelectionBarAction(
            icon = rememberVectorPainter(Icons.Outlined.ContentCopy),
            label = stringResource(R.string.action_copy),
            enabled = copyEnabled,
            onClick = onCopy,
        )
        SelectionBarAction(
            icon = rememberVectorPainter(Icons.AutoMirrored.Outlined.Send),
            label = stringResource(R.string.action_forward),
            enabled = selectedCount > 0,
            onClick = onForward,
        )
        SelectionBarAction(
            icon = painterResource(R.drawable.ic_trash),
            label = stringResource(R.string.action_delete),
            enabled = selectedCount > 0,
            tint = cs.error,
            onClick = onDelete,
        )
    }
}

@Composable
private fun SelectionBarAction(
    icon: Painter,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(
        modifier = Modifier
            .width(72.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { role = Role.Button }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = label,
            style = RelayText.BubbleMeta,
            color = tint,
        )
    }
}

/**
 * One bubble row in multi-select: the circle sits at the start
 * edge and the bubble shifts over to make room, both on
 * Material standard's default spatial spring. While selection
 * is on, a tap anywhere on the bubble toggles it — the overlay
 * intercepts the bubble's own tap/long-press (viewer, links,
 * reaction bar) so nothing else fires mid-selection. Hidden
 * rows (chunk parts, collapsed stack members) pass
 * [selectable] false and render untouched, no circle, no shift.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MessageSelectionRow(
    selectionMode: Boolean,
    selectable: Boolean,
    selected: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val active = selectionMode && selectable
    val inset by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (active) 48.dp else 0.dp,
        animationSpec = com.relay.sms.ui.theme.RelayMotion.defaultSpatial(),
        label = "messageSelectionInset",
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (inset > 0.dp) {
            Box(
                modifier = Modifier.width(inset),
                contentAlignment = Alignment.Center,
            ) {
                SelectionCircle(selected = selected)
            }
        }
        Box(modifier = Modifier.weight(1f)) {
            Column { content() }
            if (active) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .semantics {
                            role = Role.Checkbox
                            this.selected = selected
                        }
                        .combinedClickable(
                            onClick = onToggle,
                            onLongClick = onToggle,
                        ),
                )
            }
        }
    }
}
