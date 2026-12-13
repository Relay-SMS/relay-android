/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.klipy.KlipyClient
import com.relay.sms.domain.gif.GifItem
import com.relay.sms.domain.gif.GifProvider
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Round 13 — the GIF tab of the emoji/GIF/sticker picker.
 *
 * The grid talks only to [GifProvider] (Klipy, the only provider) — it
 * never imports the Klipy client directly except to construct the default one
 * below; a future DI wiring can inject the provider instead. A blank query
 * shows trending GIFs.
 *
 * Search is live and debounced: the picker panel submits the typed text
 * ~500 ms after the user stops typing (or immediately on enter) via
 * [GifSearchQuery.submit] — one API call per pause, never per keystroke.
 * A blank query shows trending GIFs.
 *
 * Behaviour: every time the tab opens it calls Trending fresh, and every
 * submitted search calls Search fresh — no caching anywhere, per Klipy's
 * rules (no partner-operated media cache). When a request fails — rate-limited
 * (HTTP 429), no network, any error — the grid shows the "unavailable" message
 * above an empty grid; it never crashes and never shows a blank screen without
 * an explanation. With no API key yet (the placeholder in `data/build.gradle.kts`),
 * the provider returns nothing and the grid shows its empty state ("No results")
 * under the attribution line.
 *
 * Tapping a GIF downloads it to a local file and calls [onGifSelected] with the
 * local `content://` URI, ready to attach as an MMS attachment through the
 * existing attachment path.
 *
 * "Powered by KLIPY" is the literal English trademark attribution Klipy asks
 * for wherever its content is shown — hardcoded, never translated. The search
 * field's "Search KLIPY" placeholder is the REQUIRED attribution (see
 * `emoji_picker_search_gif`).
 */
@Composable
fun GifGrid(
    modifier: Modifier = Modifier,
    onGifSelected: (String) -> Unit,
    /**
     * Encrypted thread + HD sending on: keep the oversize MEDIUM
     * rendition so staging chunks it like an attached GIF.
     * Otherwise the download walks down to MMS size.
     */
    keepOversizeGif: Boolean = false,
) {
    val context = LocalContext.current
    val provider: GifProvider = remember(context) { KlipyClient(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val query by GifSearchQuery.submittedQuery.collectAsState()
    var gifs by remember { mutableStateOf<List<GifItem>>(emptyList()) }
    var showUnavailable by remember { mutableStateOf(false) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    // Recently used GIFs (Kristin 2026-12-13): only slugs are
    // stored, fresh URLs come from the Items API on tab open.
    val recentsStore = remember(context) { PickerRecentsStore(context.applicationContext) }
    val recentSlugs by recentsStore.gifRecents.collectAsState(initial = emptyList())
    var recentGifs by remember { mutableStateOf<List<GifItem>>(emptyList()) }
    LaunchedEffect(recentSlugs) {
        recentGifs = if (recentSlugs.isEmpty()) {
            emptyList()
        } else {
            when (val result = provider.items(recentSlugs)) {
                is Outcome.Success -> result.value
                is Outcome.Failure -> emptyList()
            }
        }
    }

    fun selectGif(gif: GifItem) {
        if (downloadingId != null) return
        downloadingId = gif.id
        scope.launch {
            when (val downloaded = provider.download(gif, keepOversizeGif)) {
                is Outcome.Success -> {
                    recentsStore.recordGif(gif.id)
                    onGifSelected(downloaded.value.toString())
                }
                is Outcome.Failure -> {
                    Timber.w("GifGrid: GIF download failed for ${gif.id}")
                }
            }
            downloadingId = null
        }
    }

    LaunchedEffect(query) {
        val requested = query
        val result = if (requested.isBlank()) provider.trending() else provider.search(requested)
        // A newer submit restarts this effect; only the latest request may
        // paint, so a slow earlier search never overwrites fresher results.
        if (GifSearchQuery.submittedQuery.value == requested) {
            when (result) {
                is Outcome.Success -> {
                    gifs = result.value
                    showUnavailable = false
                }
                is Outcome.Failure -> {
                    gifs = emptyList()
                    showUnavailable = true
                    Timber.w("GifGrid: GIF request failed, showing the unavailable message")
                }
            }
        }
    }

    Column(modifier = modifier) {
        if (query.isBlank() && recentGifs.isNotEmpty()) {
            PickerRecentsHeader(
                headerStart = 16.dp,
                onClear = { scope.launch { recentsStore.clearGifs() } },
            )
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = GIF_GRID_GAP),
                horizontalArrangement = Arrangement.spacedBy(GIF_GRID_GAP),
            ) {
                itemsIndexed(recentGifs, key = { _, gif -> "recent-${gif.id}" }) { _, gif ->
                    val ratio = if (gif.width > 0 && gif.height > 0) {
                        gif.width.toFloat() / gif.height.toFloat()
                    } else {
                        1f
                    }
                    Box(
                        modifier = Modifier
                            .height(RECENT_GIF_HEIGHT)
                            .width(RECENT_GIF_HEIGHT * ratio),
                    ) {
                        GifTile(
                            gif = gif,
                            enabled = downloadingId == null,
                            onClick = { selectGif(gif) },
                        )
                    }
                }
            }
        }
        if (showUnavailable) {
            Text(
                text = stringResource(R.string.gif_search_unavailable),
                style = RelayText.Preview,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (gifs.isEmpty()) {
            RelayEmptyState(
                icon = Icons.Outlined.Image,
                headline = stringResource(R.string.thread_search_no_results),
                modifier = Modifier.weight(1f),
            )
        } else {
            // Round 20 — masonry, like Klipy's own mobile site: two columns,
            // each tile half the width and as tall as its GIF's own aspect
            // ratio, instead of three square-cropped columns.
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(GIF_COLUMNS),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(GIF_GRID_GAP),
                horizontalArrangement = Arrangement.spacedBy(GIF_GRID_GAP),
                verticalItemSpacing = GIF_GRID_GAP,
            ) {
                items(gifs, key = { it.id }) { gif ->
                    GifTile(
                        gif = gif,
                        enabled = downloadingId == null,
                        onClick = { selectGif(gif) },
                    )
                }
            }
        }
        // Klipy brand mark: the literal English attribution, everywhere
        // the API is used. Hardcoded on purpose — it is a trademark, not copy.
        Text(
            text = "Powered by KLIPY",
            style = RelayText.Preview,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        )
    }
}

/**
 * One grid cell: the GIF thumbnail, animated through Coil's `GifDecoder`
 * (`io.coil-kt:coil-gif`). The tile is as tall as the GIF itself — half the
 * grid wide, height from the GIF's own aspect ratio (the same ratio in every
 * tier, so the MEDIUM dimensions describe the SMALL thumbnail too; missing
 * dimensions fall back to square). The downloaded file is the real animated
 * GIF, and it stays animated when sent as an MMS attachment: the send path
 * never JPEG-compresses a GIF, and an oversized MEDIUM rendition falls back
 * to the SMALL one at download time (see the provider's
 * [GifProvider.download]).
 *
 * The thumbnail request disables Coil's disk cache on purpose: Klipy's terms
 * prohibit a partner-operated media cache, so no thumbnail is ever written
 * to disk. The single GIF the user taps is staged in `cacheDir` for the
 * outgoing MMS (see the provider), never re-served as a thumbnail.
 */
@Composable
private fun GifTile(gif: GifItem, enabled: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val gifImageLoader = rememberGifImageLoader()
    val tileRatio = if (gif.width > 0 && gif.height > 0) {
        gif.width.toFloat() / gif.height.toFloat()
    } else {
        1f
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(tileRatio)
            .clip(RoundedCornerShape(GIF_TILE_CORNER))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(gif.thumbnailUrl)
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(true)
                .build(),
            imageLoader = gifImageLoader,
            contentDescription = gif.title.ifBlank { null },
            // Fit, never Crop: with missing dimensions the tile
            // falls back to square, and Crop would cut the sides
            // off a landscape GIF there.
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private const val GIF_COLUMNS = 2
private val GIF_GRID_GAP = 4.dp
private val GIF_TILE_CORNER = 12.dp

/** Recently used row tile height; width follows each GIF's ratio. */
private val RECENT_GIF_HEIGHT = 84.dp
