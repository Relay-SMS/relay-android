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
import com.relay.sms.ui.theme.RelayText
import java.io.File

/**
 * Sticker tab of the new picker (round 13, extended round A): the
 * built-in "Relay" pack first — the same Twemoji graphics as the
 * emoji grid, the expressive subset ([STICKER_EMOJIS]) rendered
 * sticker-sized — then one titled section per installed custom pack.
 *
 * Section titles use the emoji grid's section-header style
 * ([RelayText.SectionHeader]) on the same vertical line as the first
 * cell. Each CUSTOM pack title carries a 3-dot (`ic_more_vert_tall`)
 * icon at the right end of the same line, opening View / Share /
 * Remove; the built-in "Relay" title has NO 3-dot and cannot be
 * removed. Tapping a built-in sticker calls [onStickerSelected]
 * with the emoji Unicode string; tapping a custom sticker calls
 * [onCustomStickerSelected] with the pack + item (the host resolves
 * the send URI — plain MMS converts WebP → PNG, E2E sends the
 * original).
 *
 * Live search: while [query] is non-blank the sections collapse to
 * a flat list across packs (titles hidden), the same as the emoji
 * tab. An empty result shows the shared "No results" line.
 *
 * Sending: a sticker goes out as an MMS image attachment. Use
 * [stickerAssetUri] for the bundled graphic's location and
 * [stickerSendUri] for a `content://` URI the MMS send path can read —
 * the `file:///android_asset/` URI alone is not readable by
 * `ContentResolver.openInputStream`.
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
) {
    val context = LocalContext.current
    val imageLoader = rememberTwemojiImageLoader()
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
        if (trimmedQuery.isEmpty()) {
            packs
        } else {
            packs.mapNotNull { pack ->
                val items = pack.items.filter { emojiMatchesQuery(it.emoji, trimmedQuery) }
                if (items.isEmpty()) null else pack.copy(items = items)
            }
        }
    }
    var menuPackId by remember { mutableStateOf<String?>(null) }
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
            if (!searching || builtinResults.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "header-builtin") {
                    Text(
                        text = stringResource(R.string.sticker_pack_relay_title),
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
            packResults.forEach { pack ->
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
                                DropdownMenu(
                                    expanded = menuPackId == pack.id,
                                    onDismissRequest = { menuPackId = null },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.sticker_pack_view)) },
                                        onClick = {
                                            menuPackId = null
                                            onViewPack(pack)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.sticker_pack_share)) },
                                        onClick = {
                                            menuPackId = null
                                            onSharePack(pack)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.sticker_pack_remove)) },
                                        onClick = {
                                            menuPackId = null
                                            onRemovePack(pack)
                                        },
                                    )
                                }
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

/**
 * One custom-pack sticker cell: the pack file rendered from
 * `filesDir/sticker_packs/<packId>/` on a transparent background —
 * a non-transparent sticker would show its baked-in background
 * here, which is why import rejects opaque files instead.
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
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(File(context.filesDir, "sticker_packs/${pack.id}/${item.file}"))
                .size(288)
                .build(),
            contentDescription = item.emoji,
            modifier = Modifier.size(STICKER_IMAGE_DP.dp),
        )
    }
}

/** Adaptive cell minimum, matching the built-in grid above. */
private const val STICKER_CELL_MIN_DP = 96

/** Rendered sticker size in the grid. */
private const val STICKER_IMAGE_DP = 80
