/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.stickers.StickerImage
import com.relay.sms.ui.theme.RelayText
import java.io.File

/**
 * Sticker tab of the picker: one titled section per pack — the
 * built-in "Relay" pack (the expressive Twemoji subset,
 * [STICKER_EMOJIS]) and every installed custom pack — ordered
 * ALPHABETICALLY by pack name, case-insensitive, the built-in pack
 * participating like any other ("Custom" sits above "Relay").
 *
 * Section titles use the emoji grid's section-header style
 * ([RelayText.SectionHeader]) on the same vertical line as the first
 * cell. Each CUSTOM pack title carries a 3-dot (`ic_more_vert_tall`)
 * icon at the right end of the same line, opening View / Share /
 * Remove in the standard menu shape; the built-in "Relay" title has
 * NO 3-dot and cannot be removed. Tapping a built-in sticker calls
 * [onStickerSelected] with the emoji Unicode string; tapping a
 * custom sticker calls [onCustomStickerSelected] with the pack +
 * item (the host resolves the send URI — plain MMS first-frame PNG,
 * E2E the original). Animated custom stickers animate in the grid
 * ([StickerImage]).
 *
 * Live search: while [query] is non-blank the sections collapse to
 * a flat list across packs (titles hidden), the same as the emoji
 * tab, keeping the alphabetical pack order. An empty result shows
 * the shared "No results" line.
 */
@Composable
fun StickerGrid(
    modifier: Modifier = Modifier,
    query: String = "",
    packs: List<StickerPack> = emptyList(),
    onStickerSelected: (String) -> Unit,
    onCustomStickerSelected: (StickerPack, StickerPackItem) -> Unit = { _, _ -> },
    onViewPack: (StickerPack) -> Unit = {},
    onSharePack: (StickerPack) -> Unit = {},
    onRemovePack: (StickerPack) -> Unit = {},
    onRenamePack: (StickerPack, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val imageLoader = rememberTwemojiImageLoader()
    val builtinTitle = stringResource(R.string.sticker_pack_relay_title)
    val trimmedQuery = query.trim()
    val searching = trimmedQuery.isNotEmpty()
    val builtinResults = remember(trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            STICKER_EMOJIS
        } else {
            STICKER_EMOJIS.filter { emojiMatchesQuery(it, trimmedQuery) }
        }
    }
    val packResults = remember(trimmedQuery, packs) {
        val filtered = if (trimmedQuery.isEmpty()) {
            packs
        } else {
            packs.mapNotNull { pack ->
                val items = pack.items.filter { emojiMatchesQuery(it.emoji, trimmedQuery) }
                if (items.isEmpty()) null else pack.copy(items = items)
            }
        }
        filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
    }
    // Sections in alphabetical order, built-in included: a null pack
    // is the built-in "Relay" section.
    val sections: List<StickerPack?> = remember(packResults, builtinTitle) {
        (listOf<StickerPack?>(null) + packResults)
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it?.title ?: builtinTitle })
    }
    var menuPackId by remember { mutableStateOf<String?>(null) }
    var renamePack by remember { mutableStateOf<StickerPack?>(null) }
    BoxWithConstraints(modifier = modifier) {
        // Same header alignment as the emoji grid: the section titles
        // sit on the same vertical line as the first cell of each row.
        val columns = maxOf(1, (maxWidth / STICKER_CELL_MIN_DP.dp).toInt())
        val cellWidth = maxWidth / columns
        val headerStart = ((cellWidth - STICKER_IMAGE_DP.dp) / 2).coerceAtLeast(0.dp)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = STICKER_CELL_MIN_DP.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val empty = builtinResults.isEmpty() && packResults.all { it.items.isEmpty() }
            if (empty) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier.padding(top = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.thread_search_no_results),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            sections.forEach { pack ->
                if (pack == null) {
                    if (!searching || builtinResults.isNotEmpty()) {
                        if (!searching) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "header-builtin") {
                                Text(
                                    text = builtinTitle,
                                    style = RelayText.SectionHeader,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        start = headerStart,
                                        end = 16.dp,
                                        top = 8.dp,
                                        bottom = 4.dp,
                                    ),
                                )
                            }
                        }
                        items(builtinResults, key = { "builtin-$it" }) { emoji ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clickable { onStickerSelected(emoji) }
                                    .padding(8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(twemojiSvgAssetUri(emoji))
                                        .size(288)
                                        .build(),
                                    imageLoader = imageLoader,
                                    contentDescription = emoji,
                                    modifier = Modifier.size(STICKER_IMAGE_DP.dp),
                                )
                            }
                        }
                    }
                } else {
                    if (!searching) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "header-${pack.id}") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = headerStart,
                                        end = 4.dp,
                                        top = 16.dp,
                                        bottom = 4.dp,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = pack.title,
                                    style = RelayText.SectionHeader,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Box {
                                    IconButton(
                                        onClick = { menuPackId = pack.id },
                                        modifier = Modifier.size(40.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_more_vert_tall),
                                            contentDescription = stringResource(
                                                R.string.sticker_pack_add_description,
                                            ),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(24.dp),
                                        )
                                    }
                                    PackMenu(
                                        expanded = menuPackId == pack.id,
                                        onDismiss = { menuPackId = null },
                                        onView = {
                                            menuPackId = null
                                            onViewPack(pack)
                                        },
                                        onShare = {
                                            menuPackId = null
                                            onSharePack(pack)
                                        },
                                        onRename = {
                                            menuPackId = null
                                            renamePack = pack
                                        },
                                        onRemove = {
                                            menuPackId = null
                                            onRemovePack(pack)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    items(pack.items, key = { "${pack.id}-${it.file}" }) { item ->
                        CustomStickerCell(
                            pack = pack,
                            item = item,
                            onClick = { onCustomStickerSelected(pack, item) },
                        )
                    }
                }
            }
        }
    }
    renamePack?.let { pack ->
        var name by remember(pack.id) { mutableStateOf(pack.title) }
        RelayDialog(
            onDismissRequest = { renamePack = null },
            title = stringResource(R.string.sticker_pack_rename),
            content = {
                RelayTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    placeholder = stringResource(R.string.sticker_pack_rename_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_save),
                    enabled = name.isNotBlank(),
                    onClick = {
                        onRenamePack(pack, name.trim())
                        renamePack = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { renamePack = null },
                )
            },
        )
    }
}

/**
 * The pack 3-dot menu, matching the standard menus (bubble /
 * overflow): 18dp rounded shape, 10dp horizontal breathing room,
 * 24dp leading icons, Remove in error red at the bottom.
 */
@Composable
private fun PackMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onView: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.padding(horizontal = 10.dp),
    ) {
        DropdownMenuItem(
            leadingIcon = {
                Icon(Icons.Outlined.Visibility, contentDescription = null, modifier = Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.sticker_pack_view)) },
            onClick = onView,
        )
        DropdownMenuItem(
            leadingIcon = {
                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.sticker_pack_share)) },
            onClick = onShare,
        )
        DropdownMenuItem(
            leadingIcon = {
                Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(24.dp))
            },
            text = { Text(stringResource(R.string.sticker_pack_rename)) },
            onClick = onRename,
        )
        DropdownMenuItem(
            leadingIcon = {
                Icon(
                    painter = painterResource(R.drawable.ic_trash),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(24.dp),
                )
            },
            text = {
                Text(
                    stringResource(R.string.sticker_pack_remove),
                    color = MaterialTheme.colorScheme.error,
                )
            },
            onClick = onRemove,
        )
    }
}

/**
 * One custom-pack sticker cell: the pack file rendered from
 * `filesDir/sticker_packs/<packId>/`, animated when the sticker is
 * (animated WebP / APNG / .tgs — see [StickerImage]).
 */
@Composable
private fun CustomStickerCell(
    pack: StickerPack,
    item: StickerPackItem,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clickable { onClick() }
            .padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        StickerImage(
            model = File(context.filesDir, "sticker_packs/${pack.id}/${item.file}"),
            contentDescription = item.emoji,
            modifier = Modifier.size(STICKER_IMAGE_DP.dp),
        )
    }
}

/** Adaptive cell minimum, matching the built-in grid above. */
private const val STICKER_CELL_MIN_DP = 96

/** Rendered sticker size in the grid. */
private const val STICKER_IMAGE_DP = 80
