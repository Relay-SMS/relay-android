/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.stickers.BuiltinRelayMixItem
import com.relay.sms.stickers.BuiltinStickerPackStore
import com.relay.sms.stickers.StickerImage
import com.relay.sms.stickers.builtinRelayMixMatchesQuery
import com.relay.sms.stickers.builtinRelayMixPack
import com.relay.sms.stickers.builtinRelayMixVisible
import com.relay.sms.stickers.relayMixInsertIndex
import com.relay.sms.stickers.rememberBuiltinRelayMixArtwork
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.pickerPanelColor
import com.relay.sms.ui.theme.pickerTabIndicatorColor
import kotlinx.coroutines.launch
import java.io.File

/**
 * Sticker tab of the picker: one titled section per pack — the
 * built-in Relay Mix pack (the flat 96-sticker WebP pack) and
 * every installed custom pack — in the
 * repository's display order (the user's manual drag order when
 * set, alphabetical otherwise; Relay Mix keeps its dragged spot).
 *
 * Section titles use the emoji grid's section-header style
 * ([RelayText.SectionHeader]) on the same vertical line as the first
 * cell. Each pack title carries a 3-dot (`ic_more_vert_tall`)
 * icon at the right end of the same line, opening View / Share /
 * Remove in the standard menu shape; the built-in Relay Mix
 * title's 3-dot holds Remove (reinstalled from Discover in the
 * manage screen, Kristin 2026-12-14), counts toward the Free pack
 * limit while installed, and its section plus its recents
 * disappear while removed or while a real Relay Mix file pack
 * replaces it (Kristin 2026-12-14). Tapping any sticker —
 * built-in included — calls [onCustomStickerSelected] with the
 * pack + item (the built-in pack is the synthetic Relay Mix
 * pack; the host resolves the send URI — plain MMS PNG
 * conversion/downscale, E2E the original WebP). Animated
 * custom stickers animate in the grid ([StickerImage]). The
 * built-in artwork extracts lazily while its section is
 * visible; until then the section shows its header only.
 *
 * Live search: while [query] is non-blank the sections collapse to
 * a flat list across packs (titles hidden), the same as the emoji
 * tab, keeping the pack order. An empty result shows
 * the shared "No results" line.
 *
 * Opening the drawer shows Recently used first when recents
 * exist, else the first pack (Kristin 2026-12-17): the panel
 * keys this grid on one key per drawer open, so a reopen never
 * restores a pack position from a previous open, while
 * switching tabs inside the same open drawer keeps the user's
 * place. Recents also load
 * asynchronously, after the grid first anchors on the first
 * pack, so the first recents emission re-anchors to the top —
 * unless the user has already scrolled or tapped a pack in
 * this session, whose choice is never yanked away.
 */
@Composable
fun StickerGrid(
    modifier: Modifier = Modifier,
    query: String = "",
    packs: List<StickerPack> = emptyList(),
    onCustomStickerSelected: (StickerPack, StickerPackItem) -> Unit = { _, _ -> },
    onViewPack: (StickerPack) -> Unit = {},
    onSharePack: (StickerPack) -> Unit = {},
    onRemovePack: (StickerPack) -> Unit = {},
    onRenamePack: (StickerPack, String) -> Unit = { _, _ -> },
    /** An inactive (dimmed, PRO) pack was tapped: open manage to swap. */
    onInactivePack: (StickerPack) -> Unit = {},
    /** Fixed bottom pack bar's plus: opens the pack install flow. */
    onAddPackClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val builtinTitle = stringResource(R.string.sticker_pack_relay_title)
    val builtinStore = remember(context) {
        BuiltinStickerPackStore(context.applicationContext)
    }
    val builtinInstalled by builtinStore.installed.collectAsState()
    val builtinPosition by builtinStore.position.collectAsState()
    val builtinVisible = builtinRelayMixVisible(
        builtinInstalled,
        packs.map { it.title },
    )
    val trimmedQuery = query.trim()
    val searching = trimmedQuery.isNotEmpty()
    // Extracts only while the section is visible (a removed or
    // shadowed Relay Mix extracts nothing); null until ready.
    val builtinArtwork by rememberBuiltinRelayMixArtwork(builtinVisible)
    val builtinResults: List<BuiltinRelayMixItem> =
        remember(trimmedQuery, builtinVisible, builtinArtwork) {
            val artwork = builtinArtwork
            when {
                !builtinVisible || artwork == null -> emptyList()
                builtinRelayMixMatchesQuery(trimmedQuery) -> artwork.items
                else -> emptyList()
            }
        }
    // Packs arrive in display order from the repository (manual
    // drag order when set, alphabetical otherwise) — preserve it.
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
    // A null pack is the built-in Relay Mix section, present
    // only while it is installed (and not replaced by a file
    // pack of the same title). It slots in by title until the
    // user drag-reorders it in Manage → Installed, then keeps
    // its dragged spot (Kristin 2026-12-14).
    val sections: List<StickerPack?> = remember(
        packResults,
        builtinVisible,
        builtinPosition,
    ) {
        if (!builtinVisible) {
            packResults
        } else {
            val insertAt = relayMixInsertIndex(
                packResults.map { it.id },
                packResults.map { it.title },
                builtinPosition,
            )
            packResults.toMutableList<StickerPack?>().apply { add(insertAt, null) }
        }
    }
    // Recently used row at the top (Kristin 2026-12-13), hidden
    // while searching. A removed pack's stickers drop out on
    // their own; an inactive pack's stay, dimmed, like its section.
    val recentsStore = remember(context) { PickerRecentsStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val storedRecents by recentsStore.stickerRecents.collectAsState(initial = emptyList())
    val resolvedRecents = remember(
        storedRecents,
        packs,
        searching,
        builtinVisible,
        builtinArtwork,
        builtinTitle,
    ) {
        if (searching) {
            emptyList()
        } else {
            storedRecents.mapNotNull { recent ->
                if (recent.packId == null) {
                    // Built-in recents go with the built-in pack,
                    // keyed by sticker file; they resolve through
                    // the synthetic pack like a custom sticker.
                    val item = builtinArtwork?.items
                        ?.firstOrNull { it.file == recent.file }
                    if (builtinVisible && item != null) {
                        ResolvedStickerRecent(
                            recent,
                            builtinRelayMixPack(builtinTitle),
                            item.toPackItem(),
                        )
                    } else {
                        null
                    }
                } else {
                    val pack = packs.firstOrNull { it.id == recent.packId }
                    val item = pack?.items?.firstOrNull { it.file == recent.file }
                    if (pack != null && item != null) {
                        ResolvedStickerRecent(recent, pack, item)
                    } else {
                        null
                    }
                }
            }
        }
    }
    val showRecents = resolvedRecents.isNotEmpty()

    // Item index where each section starts in the grid (its
    // header, or its first sticker while searching), -1 when the
    // section emits nothing. The bottom pack bar taps scroll to
    // these, and the visible-section highlight reads them back.
    val sectionStarts = remember(sections, searching, builtinResults, showRecents) {
        var next = if (builtinResults.isEmpty() && packResults.all { it.items.isEmpty() }) 1 else 0
        if (showRecents) next += 2
        sections.map { pack ->
            when {
                pack == null && searching && builtinResults.isEmpty() -> -1
                pack == null -> {
                    val start = next
                    next += (if (searching) 0 else 1) + builtinResults.size
                    start
                }
                else -> {
                    val start = next
                    next += (if (searching) 0 else 1) + pack.items.size
                    start
                }
            }
        }
    }
    // The panel keys this grid per drawer open: a fresh open
    // starts at the top (Recently used, or the first pack with
    // no recents); leaving and returning to this tab inside
    // the same open drawer restores the user's pack position.
    val gridState = rememberSaveable(saver = LazyGridState.Saver) {
        LazyGridState()
    }
    // The user scrolled or tapped a pack this session: their
    // position wins over the recents re-anchor below. Saved
    // like the grid state, so a tab switch inside the drawer
    // cannot re-arm the re-anchor.
    var userPositionedGrid by rememberSaveable { mutableStateOf(false) }
    var recentsPositioned by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(gridState) {
        gridState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                userPositionedGrid = true
            }
        }
    }
    // Recents arrive asynchronously (DataStore), after the grid
    // has anchored on the first pack; without this the recents
    // insert above the viewport and the drawer opens on the
    // first pack with Recently used hidden (Kristin
    // 2026-12-17). Only the first emission in a session
    // re-anchors, and never over a user-chosen position.
    LaunchedEffect(showRecents) {
        if (showRecents && !recentsPositioned) {
            recentsPositioned = true
            if (!userPositionedGrid) {
                gridState.scrollToItem(0)
            }
        }
    }
    val activeSection by remember(sectionStarts) {
        derivedStateOf {
            val firstVisible = gridState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: 0
            activeStickerSection(sectionStarts, firstVisible)
        }
    }
    var menuPackId by remember { mutableStateOf<String?>(null) }
    var builtinMenuOpen by remember { mutableStateOf(false) }
    var renamePack by remember { mutableStateOf<StickerPack?>(null) }
    // Backdrop blur for the fixed bottom pack bar (Kristin
    // 2026-12-15, still sharp 2026-12-17): the bar is 80%
    // opacity over a blurred copy of the grid scrolling under
    // it. Compose has no backdrop-blur modifier, so the grid
    // records itself into [backdropLayer] each draw and draws
    // that layer sharp; the bar then draws the SAME layer with
    // a blur render effect toggled on only for its own draw
    // (the platform backdrop-blur recipe). The earlier
    // two-layer version — a second layer recording the first,
    // render effect set in a SideEffect — never showed the
    // blur on device: the bar kept painting the sharp grid
    // through its translucent panel. The radius matches the
    // picker overlay's blur (EmojiPickerPanel). Below
    // Android 12 the render effect is a no-op and the bar
    // looks exactly as it did before — translucent, stickers
    // dimmed under it.
    val backdropLayer = rememberGraphicsLayer()
    val density = LocalDensity.current
    val packBarBlurEffect = remember(density) {
        val radiusPx = with(density) { PACK_BAR_BLUR_DP.dp.toPx() }
        BlurEffect(radiusPx, radiusPx)
    }
    BoxWithConstraints(modifier = modifier) {
        // Same header alignment as the emoji grid: the section titles
        // sit on the same vertical line as the first cell of each row.
        val columns = maxOf(1, (maxWidth / STICKER_CELL_MIN_DP.dp).toInt())
        val cellWidth = maxWidth / columns
        val headerStart = ((cellWidth - STICKER_IMAGE_DP.dp) / 2).coerceAtLeast(0.dp)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = STICKER_CELL_MIN_DP.dp),
            state = gridState,
            // Bottom padding clears the fixed pack bar so the
            // last row can scroll fully above it.
            contentPadding = PaddingValues(bottom = PACK_BAR_HEIGHT_DP.dp + 8.dp),
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    val layerSize = IntSize(size.width.toInt(), size.height.toInt())
                    backdropLayer.record(this, layoutDirection, layerSize) {
                        this@drawWithContent.drawContent()
                    }
                    drawLayer(backdropLayer)
                },
        ) {
            val empty = builtinResults.isEmpty() &&
                packResults.all { it.items.isEmpty() } &&
                !(builtinVisible && builtinArtwork == null && !searching)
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
            if (showRecents) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "header-recents") {
                    PickerRecentsHeader(
                        headerStart = headerStart,
                        onClear = { scope.launch { recentsStore.clearStickers() } },
                    )
                }
                item(span = { GridItemSpan(maxLineSpan) }, key = "recents-row") {
                    RecentStickersRow(
                        resolvedRecents = resolvedRecents,
                        onRecord = { recent ->
                            scope.launch { recentsStore.recordSticker(recent) }
                        },
                        onCustomStickerSelected = onCustomStickerSelected,
                        onInactivePack = onInactivePack,
                    )
                }
            }
            sections.forEachIndexed { sectionIndex, pack ->
                // Header title spacing (Kristin 2026-12-14): the
                // first header sits 8dp under the tabs/search,
                // every later header 16dp below the stickers
                // above it — the emoji sections' rule, whichever
                // pack (Relay Mix included) comes first.
                val headerTop = if (!showRecents && sectionIndex == 0) 8.dp else 16.dp
                if (pack == null) {
                    if (!searching || builtinResults.isNotEmpty()) {
                        if (!searching) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "header-builtin") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = headerStart,
                                            end = 4.dp,
                                            top = headerTop,
                                            bottom = 4.dp,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = builtinTitle,
                                        style = RelayText.SectionHeader,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Box {
                                        IconButton(
                                            onClick = { builtinMenuOpen = true },
                                            modifier = Modifier.size(40.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(
                                                    R.drawable.ic_more_vert_tall,
                                                ),
                                                contentDescription = stringResource(
                                                    R.string.sticker_pack_add_description,
                                                ),
                                                tint = MaterialTheme.colorScheme
                                                    .onSurfaceVariant,
                                                modifier = Modifier.size(24.dp),
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = builtinMenuOpen,
                                            onDismissRequest = { builtinMenuOpen = false },
                                            shape = RoundedCornerShape(18.dp),
                                            modifier = Modifier.padding(horizontal = 10.dp),
                                        ) {
                                            DropdownMenuItem(
                                                leadingIcon = {
                                                    Icon(
                                                        painter = painterResource(
                                                            R.drawable.ic_trash,
                                                        ),
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(24.dp),
                                                    )
                                                },
                                                text = {
                                                    Text(
                                                        stringResource(
                                                            R.string.sticker_pack_remove,
                                                        ),
                                                        color = MaterialTheme.colorScheme.error,
                                                    )
                                                },
                                                onClick = {
                                                    builtinMenuOpen = false
                                                    builtinStore.setInstalled(false)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        items(builtinResults, key = { "builtin-${it.file}" }) { item ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clickable {
                                        scope.launch {
                                            recentsStore.recordSticker(
                                                StickerRecent(
                                                    null,
                                                    item.file,
                                                    item.emoji,
                                                ),
                                            )
                                        }
                                        onCustomStickerSelected(
                                            builtinRelayMixPack(builtinTitle),
                                            item.toPackItem(),
                                        )
                                    }
                                    .padding(8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                StickerImage(
                                    model = item.artworkFile,
                                    contentDescription = item.emoji,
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
                                        top = headerTop,
                                        bottom = 4.dp,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = pack.title,
                                    style = RelayText.SectionHeader,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .weight(1f)
                                        .alpha(if (pack.active) 1f else 0.5f),
                                )
                                if (!pack.active) {
                                    com.relay.sms.ui.screens.license.ProPill()
                                }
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
                        Box(
                            modifier = Modifier.alpha(
                                if (pack.active) 1f else 0.5f,
                            ),
                        ) {
                            CustomStickerCell(
                                pack = pack,
                                item = item,
                                onClick = {
                                    if (pack.active) {
                                        scope.launch {
                                            recentsStore.recordSticker(
                                                StickerRecent(pack.id, item.file, item.emoji),
                                            )
                                        }
                                        onCustomStickerSelected(pack, item)
                                    } else {
                                        onInactivePack(pack)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        StickerPackBar(
            sections = sections,
            builtinTitle = builtinTitle,
            builtinCoverFile = builtinArtwork?.coverFile,
            activeSection = activeSection,
            backdropLayer = backdropLayer,
            packBarBlurEffect = packBarBlurEffect,
            gridState = gridState,
            containerHeight = maxHeight,
            onAddPackClick = onAddPackClick,
            onPackTap = { index ->
                userPositionedGrid = true
                val target = sectionStarts.getOrElse(index) { -1 }
                if (target >= 0) {
                    scope.launch { gridState.animateScrollToItem(target) }
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
    renamePack?.let { pack ->
        RenamePackDialog(
            pack = pack,
            onDismiss = { renamePack = null },
            onRename = { title ->
                onRenamePack(pack, title)
                renamePack = null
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
internal fun PackMenu(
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
                Icon(
                    Icons.AutoMirrored.Outlined.Send,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            },
            text = { Text(stringResource(R.string.action_send)) },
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

/** The rename-pack popup, shared by the drawer and the manage screen. */
@Composable
internal fun RenamePackDialog(
    pack: StickerPack,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var name by remember(pack.id) { mutableStateOf(pack.title) }
    RelayDialog(
        onDismissRequest = onDismiss,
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
            RelayPillButton(
                text = stringResource(R.string.action_save),
                enabled = name.isNotBlank(),
                onClick = { onRename(name.trim()) },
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

/**
 * Kristin 2026-12-03 — the sticker tab's fixed bottom pack bar:
 * 45dp high, translucent panel colour at 80% opacity over a
 * blurred copy of the grid scrolling under it (Kristin
 * 2026-12-15 — it was opacity only before, stickers showed
 * through sharp; the capture lives in [StickerGrid], this bar
 * draws [backdropLayer] blurred, clipped to itself, shifted so
 * the slice behind the bar lines up with the grid). The
 * install plus is FIXED at the left; the
 * pack icons beside it scroll horizontally when more packs
 * than fit. Each pack icon is 27dp, unclipped; the
 * active pack (tapped, or the one currently visible in the
 * grid) carries the highlight behind it — #4A4A4A in dark
 * mode, the same colour as the active picker tab
 * ([pickerTabIndicatorColor]; light mode its
 * surfaceContainerHighest equivalent). Tapping an icon
 * scrolls the grid so that pack's title sits right under the
 * search bar.
 */
@Composable
private fun StickerPackBar(
    sections: List<StickerPack?>,
    builtinTitle: String,
    builtinCoverFile: File?,
    activeSection: Int,
    backdropLayer: GraphicsLayer,
    packBarBlurEffect: BlurEffect,
    gridState: LazyGridState,
    containerHeight: Dp,
    onAddPackClick: (() -> Unit)?,
    onPackTap: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val rowState = rememberLazyListState()
    LaunchedEffect(activeSection) {
        if (activeSection >= 0) rowState.animateScrollToItem(activeSection)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(PACK_BAR_HEIGHT_DP.dp)
            // Blurred grid slice behind the bar, clipped to the
            // bar so nothing paints over the grid above it; the
            // translucent panel colour then veils it as before.
            .clipToBounds()
            .drawBehind {
                // Read the grid's scroll position so this bar
                // redraws (and re-blurs the new slice) on every
                // scroll frame; the recorded layer alone is not
                // snapshot state and would leave a stale slice.
                gridState.firstVisibleItemIndex
                gridState.firstVisibleItemScrollOffset
                val shiftPx = containerHeight.toPx() - size.height
                backdropLayer.renderEffect = packBarBlurEffect
                try {
                    withTransform({ translate(left = 0f, top = -shiftPx) }) {
                        drawLayer(backdropLayer)
                    }
                } finally {
                    // The grid draws this same layer sharp on
                    // the next frame; never leave the blur on.
                    backdropLayer.renderEffect = null
                }
            }
            .background(pickerPanelColor(cs).copy(alpha = 0.8f))
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onAddPackClick != null) {
            PickerSearchAddButton(onClick = onAddPackClick)
            Spacer(modifier = Modifier.width(4.dp))
        }
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(horizontal = 2.dp),
            modifier = Modifier.weight(1f),
        ) {
            itemsIndexed(sections, key = { _, pack -> pack?.id ?: "builtin" }) { index, pack ->
                PackBarIcon(
                    pack = pack,
                    title = pack?.title ?: builtinTitle,
                    builtinCoverFile = builtinCoverFile,
                    selected = index == activeSection,
                    onClick = { onPackTap(index) },
                )
            }
        }
    }
}

/** One pack icon in the bottom bar: 27dp, unclipped. */
@Composable
private fun PackBarIcon(
    pack: StickerPack?,
    title: String,
    builtinCoverFile: File?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(37.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) pickerTabIndicatorColor(cs) else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // No rounded clip over the artwork: a sticker canvas
        // corner stays visible (the selected highlight behind
        // it keeps its own rounded shape).
        val iconModifier = Modifier.size(PACK_ICON_DP.dp)
        if (pack == null) {
            // The Relay Mix cover, once its artwork is extracted.
            builtinCoverFile?.let { cover ->
                StickerImage(
                    model = cover,
                    contentDescription = title,
                    modifier = iconModifier,
                )
            }
        } else {
            StickerImage(
                model = File(
                    context.filesDir,
                    "sticker_packs/${pack.id}/${pack.coverFile}",
                ),
                contentDescription = title,
                modifier = iconModifier,
            )
        }
    }
}

/**
 * Which section is active for the grid's first visible item:
 * the last section whose start index is at or above it.
 * Sections that emit nothing (-1) never win, and while the
 * Recently used header/row (above every section) is at the
 * top no pack is active (-1), so the bottom bar does not
 * highlight the first pack over the recents (Kristin
 * 2026-12-17). Pure, unit-tested.
 */
internal fun activeStickerSection(sectionStarts: List<Int>, firstVisibleIndex: Int): Int {
    var active = -1
    sectionStarts.forEachIndexed { index, start ->
        if (start in 0..firstVisibleIndex) active = index
    }
    return active
}

/** Fixed bottom pack bar height (Kristin's Figma: 45). */
private const val PACK_BAR_HEIGHT_DP = 45

/** Pack bar backdrop blur radius, matching the picker overlay's blur. */
private const val PACK_BAR_BLUR_DP = 18

/** Pack icon size in the bottom bar (Kristin's Figma: ~27). */
private const val PACK_ICON_DP = 27

/** Adaptive cell minimum, matching the built-in grid above. */
private const val STICKER_CELL_MIN_DP = 96

/** Rendered sticker size in the grid. */
private const val STICKER_IMAGE_DP = 80

/** A recent sticker resolved against the installed packs. */
private data class ResolvedStickerRecent(
    val recent: StickerRecent,
    val pack: StickerPack?,
    val item: StickerPackItem?,
)

/**
 * The recently used sticker row: one horizontally scrolling row of
 * the usual sticker cells, most recent first. Built-in and custom
 * stickers mix in use order; an inactive pack's stickers stay
 * dimmed and tap through to the swap prompt, like their section.
 */
@Composable
private fun RecentStickersRow(
    resolvedRecents: List<ResolvedStickerRecent>,
    onRecord: (StickerRecent) -> Unit,
    onCustomStickerSelected: (StickerPack, StickerPackItem) -> Unit,
    onInactivePack: (StickerPack) -> Unit,
) {
    LazyRow(modifier = Modifier.fillMaxWidth()) {
        itemsIndexed(
            resolvedRecents,
            key = { _, resolved -> "recent-${resolved.recent.key}" },
        ) { _, resolved ->
            val pack = resolved.pack
            val item = resolved.item
            Box(
                modifier = Modifier
                    .width(STICKER_CELL_MIN_DP.dp)
                    .alpha(if (pack == null || pack.active) 1f else 0.5f),
            ) {
                if (pack != null && item != null) {
                    CustomStickerCell(
                        pack = pack,
                        item = item,
                        onClick = {
                            if (pack.active) {
                                onRecord(resolved.recent)
                                onCustomStickerSelected(pack, item)
                            } else {
                                onInactivePack(pack)
                            }
                        },
                    )
                }
            }
        }
    }
}
