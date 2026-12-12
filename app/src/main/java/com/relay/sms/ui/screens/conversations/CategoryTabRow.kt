/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.brandBlue

/**
 * Round 11 — the category tab row above the conversation list.
 *
 * One fully rounded pill per visible category (plus All), horizontally
 * scrollable. A pill is ALWAYS a full pill: the corner radius stays 24dp
 * when selected — it never morphs squarer. Only the colours animate
 * Categories overhaul — bordered pills like the sticker pills:
 * unselected = surface + outline, selected = filled with the
 * category colour (brand blue when it has none).
 *
 * Tap selects the category (tapping the selected pill again, or All,
 * clears the filter). Long-press opens the category menu (bottom
 * sheet: Mute, Delete all messages, Mark all as read, Auto-delete
 * after 24 hours); All cannot be muted, so long-press on All does
 * nothing. A muted category shows a small muted-bell icon so the
 * state is visible.
 *
 * The unread count shows only when it is > 0. Tabs for empty categories
 * never reach this row — the ViewModel only exposes categories with at
 * least one conversation (All always shows).
 *
 * Round 64 — the user's custom categories render as pills after the
 * built-ins, in the user's order, with the category's colour as the
 * pill's whole background (round 67 — the little colour dot is gone).
 * A custom pill long-press opens the custom category menu (Mute,
 * Delete all, Mark all as read, Auto-delete 24h), like the built-in
 * one. A trailing "+" circle opens the categories management screen
 * (create / rename / reorder / delete); it shows whenever the row
 * shows, so the first category can be created from here too.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CategoryTabRow(
    tabs: List<CategoryTab>,
    selectedCategory: MessageCategory?,
    onSelect: (MessageCategory?) -> Unit,
    onCategoryMenu: (MessageCategory) -> Unit,
    customTabs: List<CustomCategoryTab> = emptyList(),
    selectedCustomCategoryId: Long? = null,
    onSelectCustom: (Long?) -> Unit = {},
    onCustomCategoryMenu: (Long) -> Unit = {},
    onManageCategories: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.height(48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(tabs, key = { it.category?.name ?: "All" }) { tab ->
            CategoryPill(
                // Round 67 — a renamed built-in shows its new name.
                label = tab.displayName ?: categoryLabel(tab.category),
                unreadCount = tab.unreadCount,
                muted = tab.muted,
                selected = tab.category == selectedCategory,
                colorArgb = tab.colorArgb,
                onSelect = { onSelect(tab.category) },
                onLongPress = { tab.category?.let(onCategoryMenu) },
            )
        }
        items(customTabs, key = { "custom:${it.id}" }) { tab ->
            CategoryPill(
                label = tab.name,
                unreadCount = tab.unreadCount,
                muted = tab.muted,
                selected = tab.id == selectedCustomCategoryId,
                colorArgb = tab.colorArgb,
                onSelect = { onSelectCustom(tab.id) },
                onLongPress = { onCustomCategoryMenu(tab.id) },
            )
        }
        if (onManageCategories != null) {
            item(key = "manage") {
                ManageCategoriesPill(onClick = onManageCategories)
            }
        }
    }
}

/**
 * Round 67 — the trailing "+" circle: a 48dp circle (the row's full
 * height) with a + in it, signifying adding another category. It
 * opens the categories management screen. It replaces the round-64
 * "Manage" pill (Tune icon + text).
 */
@Composable
private fun ManageCategoriesPill(onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    // Barebones licensing — custom categories are Pro: dimmed to 50%
    // with the PRO pill for free users; the tap explains (the caller
    // intercepts) instead of opening the management screen.
    val isPro = rememberIsPro()
    Box(contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(cs.surface)
                .border(1.5.dp, cs.outline, CircleShape)
                .combinedClickable(onClick = onClick)
                .proDim(isPro),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = stringResource(R.string.custom_categories_manage),
                tint = cs.onSurface,
                modifier = Modifier.size(24.dp),
            )
        }
        if (!isPro) {
            ProPill(modifier = Modifier.align(Alignment.TopEnd))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CategoryPill(
    label: String,
    unreadCount: Int,
    muted: Boolean,
    selected: Boolean,
    colorArgb: Int? = null,
    onSelect: () -> Unit,
    onLongPress: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Categories overhaul — bordered pills, like the sticker
    // pills: an unselected pill is surface with a 1.5dp outline
    // (the category's colour when it has one, label in that
    // colour); the selected pill fills with its colour — the
    // custom colour, or the brand blue when it has none — with
    // white text (the palette is WCAG AA against white).
    val customColor = colorArgb?.let { Color(it) }
    val containerColor by animateColorAsState(
        targetValue = when {
            selected -> customColor ?: brandBlue()
            else -> cs.surface
        },
        label = "categoryPillContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            selected -> Color.White
            customColor != null -> customColor
            else -> cs.onSurface
        },
        label = "categoryPillContent",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            selected -> customColor ?: brandBlue()
            customColor != null -> customColor
            else -> cs.outline
        },
        label = "categoryPillBorder",
    )
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(24.dp))
            .background(containerColor)
            .border(1.5.dp, borderColor, RoundedCornerShape(24.dp))
            .combinedClickable(
                onClick = onSelect,
                onLongClick = onLongPress,
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
            )
            if (unreadCount > 0) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = unreadCount.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = contentColor.copy(alpha = 0.7f),
                )
            }
            if (muted) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Outlined.NotificationsOff,
                    contentDescription = null,
                    tint = contentColor.copy(alpha = 0.7f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** The label for a tab: All for `null`, the category name otherwise. Shared with Settings. */
@Composable
fun categoryLabel(category: MessageCategory?): String = stringResource(
    when (category) {
        null -> R.string.category_all
        MessageCategory.PERSONAL -> R.string.category_personal
        MessageCategory.OTP -> R.string.category_otp
        MessageCategory.PROMOTIONAL -> R.string.category_promotional
        MessageCategory.TRANSACTIONS -> R.string.category_transactions
        MessageCategory.OTHER -> R.string.category_other
    },
)
