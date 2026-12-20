/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.pickerPanelColor
import com.relay.sms.ui.theme.pickerTabIndicatorColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Round 13 — the composer emoji/GIF/sticker picker: a bottom panel that does NOT
 * overlay the messages. It lives in the thread screen's bottom bar in place of the
 * composer, so the message list shrinks and the latest messages stay visible, like
 * a keyboard — and the keyboard stays hidden while it is open. This is NOT the
 * reaction picker ([ReactionEmojiPickerSheet]): that one reacts to a message, this
 * one inserts emoji/GIF/sticker into the draft.
 *
 * The grids themselves ([EmojiGrid], [GifGrid], [StickerGrid]) are owned by the
 * other round-13 subagents; this file is only the shell: drag handle, search bar,
 * sliding tab indicator, and the content area that hosts them.
 */
enum class EmojiPickerTab(
    @DrawableRes val iconRes: Int,
    /** Search placeholder for the tab — also its TalkBack label. */
    @StringRes val labelRes: Int,
) {
    EMOJI(R.drawable.ic_emoji_happy_outline, R.string.emoji_picker_search_emoji),
    GIF(R.drawable.ic_gif, R.string.emoji_picker_search_gif),
    STICKER(R.drawable.ic_sticker, R.string.emoji_picker_search_sticker),
}

/**
 * Round 13 — the composer picker button: the last-used tab's icon, plus the tap
 * that opens the panel to that tab. Bundled like [ScheduleMenuActions] so the
 * composer stays within the parameter-count limit.
 */
data class EmojiPickerButton(val iconRes: Int, val onClick: () -> Unit)

/**
 * Round 13 — the last-used picker tab, persisted across restarts so the composer
 * icon and the panel reopen on the tab the user last used. This is UI state, not
 * a user-facing setting, so it lives in its own small DataStore file instead of
 * [com.relay.sms.domain.settings.AppSettings] — the same `preferencesDataStore`
 * pattern as [com.relay.sms.data.local.datastore.RecentReactionsStore], no new
 * storage mechanism, no Settings screen row.
 */
class EmojiPickerTabStore(context: Context) {
    private val dataStore: DataStore<Preferences> = context.emojiPickerDataStore

    /** The stored tab; [EmojiPickerTab.EMOJI] until the user has picked a tab. */
    val tab: Flow<EmojiPickerTab> = dataStore.data
        .map { prefs ->
            prefs[KEY_TAB]?.let { runCatching { EmojiPickerTab.valueOf(it) }.getOrNull() }
                ?: EmojiPickerTab.EMOJI
        }
        .catch { emit(EmojiPickerTab.EMOJI) }

    suspend fun setTab(tab: EmojiPickerTab) {
        runCatching {
            dataStore.edit { prefs -> prefs[KEY_TAB] = tab.name }
        }
    }

    companion object {
        private val KEY_TAB = stringPreferencesKey("picker.lastTab")
    }
}

private val Context.emojiPickerDataStore by preferencesDataStore(name = "emoji_picker")

/**
 * Too-many-packs overlay state + actions, bundled so the panel
 * stays within the parameter limit. Null = no overlay.
 */
data class StickerPackLimitActions(
    val onRemovePacks: () -> Unit,
    val onUpgradeToPro: () -> Unit,
)

/**
 * The picker panel shell. It sits BELOW the composer (round 14 — the message box
 * stays visible above it, so picked emojis land in a draft the user can see).
 * Enters by growing from 0 to the midway height; the back arrow ([onClose] is
 * only called after the shrink animation finishes, so the panel shrinks away
 * instead of popping).
 *
 * Drag is FREE: the handle can be dragged to any height between 0 and
 * full; on release the panel snaps to the nearest of the two resting heights
 * (midway = half the space below the composer, as in Kristin's screenshot;
 * full = up to the bottom of the top header, round 17 — the old 85% guess
 * overlapped the header on her phone). Round A — dragging DOWN past the
 * close threshold ([DRAG_CLOSE_FRACTION] of the midway height) closes the
 * panel: the height animates to 0 and [onClose] runs. The keyboard
 * button and the back gesture close it too
 * (the back route lives in the screens: a `BackHandler` on the picker's
 * open state — it was missing before round A and is added alongside).
 */
@Suppress("LongParameterList")
@Composable
fun EmojiPickerPanel(
    selectedTab: EmojiPickerTab,
    onTabSelected: (EmojiPickerTab) -> Unit,
    onClose: () -> Unit,
    onEmojiSelected: (String) -> Unit,
    onStickerSelected: (String) -> Unit,
    onGifSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Round A — the installed custom packs shown as sections in the
     * sticker tab (the built-in Relay Mix section slots in by
     * title while installed and is not in this list).
     */
    packs: List<StickerPack> = emptyList(),
    /** Round A — a tap on a custom-pack sticker (pack + item). */
    onCustomStickerSelected: (StickerPack, StickerPackItem) -> Unit = { _, _ -> },
    /** Round A — the pack 3-dot menu: open the detail view. */
    onViewPack: (StickerPack) -> Unit = {},
    /** Round A — the pack 3-dot menu: share the pack as a .zip. */
    onSharePack: (StickerPack) -> Unit = {},
    /** Round A — the pack 3-dot menu: remove the pack (confirmed). */
    onRemovePack: (StickerPack) -> Unit = {},
    /** Pack 3-dot menu: rename the pack. */
    onRenamePack: (StickerPack, String) -> Unit = { _, _ -> },
    onInactivePack: (StickerPack) -> Unit = {},
    /**
     * Free with more than three installed packs (Kristin
     * 2026-12-13): non-null covers the sticker drawer with
     * the too-many-packs overlay instead of pack swaps.
     */
    stickerPackLimit: StickerPackLimitActions? = null,
    /**
     * When non-null, the sticker tab's fixed bottom pack bar
     * shows its circled-plus ([PickerSearchAddButton]) opening
     * the pack install flow (Kristin 2026-12-03: the plus moved
     * out of the search bar into that bar; the search bar's
     * left slot is now the magnifier on every tab).
     */
    onAddPackClick: (() -> Unit)? = null,
    /**
     * Round 14 — height (px) of the composer stacked above the panel: the resting
     * heights are fractions of the space BELOW it, so composer + panel never
     * exceed the screen. `0f` keeps the old full-screen fractions.
     */
    reservedTopPx: Float = 0f,
    /**
     * Round 17 — height (px) of the top header: the FULL height stops at its
     * bottom edge, so a fully-dragged panel never overlaps the header.
     * `0f` (not measured yet) falls back to the old 85% fraction.
     */
    reservedHeaderPx: Float = 0f,
    /**
     * Round 20 — height (px) of the open keyboard: the resting heights are
     * fractions of the space above it, so opening the keyboard while the
     * panel is tall shrinks the panel instead of pushing the composer off
     * the top of the screen. `0f` when the keyboard is closed.
     */
    reservedBottomPx: Float = 0f,
    /** Encrypted thread + HD on: Klipy GIFs keep the oversize rendition and chunk. */
    keepOversizeGif: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val screenHeightPx = with(density) {
        LocalConfiguration.current.screenHeightDp.dp.toPx()
    }
    val minPx = with(density) { MIN_HEIGHT_DP.dp.toPx() }
    val availablePx = (screenHeightPx - reservedTopPx - reservedBottomPx).coerceAtLeast(minPx)
    val midwayPx = (availablePx * MIDWAY_FRACTION).coerceAtLeast(minPx)
    // Round 17 — full is the space between the header's bottom edge and the
    // composer, so the dragged panel stops exactly at the header instead of
    // overlapping it; the 85% fraction is only the pre-measure fallback.
    // Round 20 — the panel's own chrome (navigation-bar padding + the 8dp
    // bottom margin) sits OUTSIDE `heightPx` but INSIDE the bottom bar, so
    // the old ceiling let the stack overlap the header by exactly that
    // much. Subtract it and the fully-dragged panel stops dead on the
    // header's bottom edge.
    val navBarPx = WindowInsets.navigationBars.getBottom(density).toFloat()
    val panelChromePx = navBarPx + with(density) { PANEL_BOTTOM_MARGIN_DP.dp.toPx() }
    val fullPx = if (reservedHeaderPx > 0f) {
        (availablePx - reservedHeaderPx - panelChromePx).coerceAtLeast(minPx)
    } else {
        (availablePx * FULL_FRACTION - panelChromePx).coerceAtLeast(minPx)
    }
    // Round 20 — the drag handler is a `pointerInput(Unit)` block, created
    // once: it would keep the FIRST composition's ceiling forever, so a
    // keyboard opening mid-session (or a reply chip arming) would leave the
    // drag clamping to a stale, taller ceiling. Read the live values.
    val latestFullPx by rememberUpdatedState(fullPx)
    val latestMidwayPx by rememberUpdatedState(midwayPx)
    val latestPackLimitOverlay by rememberUpdatedState(
        stickerPackLimit != null && selectedTab == EmojiPickerTab.STICKER,
    )
    // Kristin's compact mockup (2026-12-16): the overlay drawer
    // rests around 400dp tall — search, icon, warning and both
    // buttons with modest breathing room — instead of opening
    // full height and leaving a tall blank below the buttons.
    // Shorter screens still cap at full height and the overlay
    // column scrolls, so large fonts never smush the buttons.
    val packLimitPx = stickerPackLimitHeightPx(
        fullPx = fullPx,
        compactPx = with(density) { PACK_LIMIT_HEIGHT_DP.dp.toPx() },
    )
    val latestPackLimitPx by rememberUpdatedState(packLimitPx)
    var heightPx by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    var panelAnimation by remember { mutableStateOf<Job?>(null) }
    var closing by remember { mutableStateOf(false) }
    // Search query, typed in the bar above the grid. On the GIF tab it searches
    // live, debounced ([GifLiveSearchEffect]): half a second after the user
    // stops typing, the query goes to [GifSearchQuery.submit] — one API call
    // per pause, never per keystroke, so the test key's shared rate limit is
    // respected. Enter still submits immediately. The emoji/sticker grids
    // filter locally on the same text. The query is cleared whenever the tab
    // changes or the panel closes, so reopening always starts from trending.
    // The field never takes focus on its own — opening the panel never summons
    // the keyboard; only an explicit tap on the field does, to type a GIF search.
    var searchQuery by remember { mutableStateOf("") }
    // One key per drawer open (Kristin 2026-12-17): the sticker
    // grid keys its saved scroll position on this, so reopening
    // the drawer starts at Recently used (or the first pack when
    // there are no recents) instead of restoring wherever the
    // grid was left last time, while switching tabs inside this
    // same open drawer keeps the user's pack position.
    val drawerSessionKey = remember { System.nanoTime() }
    val keyboardController = LocalSoftwareKeyboardController.current

    fun submitSearch() {
        GifSearchQuery.submit(searchQuery)
        keyboardController?.hide()
    }

    fun clearSearchQuery() {
        searchQuery = ""
        GifSearchQuery.clear()
    }

    // One in-flight height animation at a time: starting a new one cancels the
    // previous, so a drag mid-spring (or a back tap mid-enter) never fights it.
    fun animateHeightTo(target: Float, durationMillis: Int, onDone: (() -> Unit)? = null) {
        panelAnimation?.cancel()
        panelAnimation = scope.launch {
            animate(heightPx, target, animationSpec = tween(durationMillis)) { value, _ ->
                heightPx = value
            }
            onDone?.invoke()
        }
    }

    fun snapToNearest() {
        if (closing) return
        // The too-many-packs overlay rests at its compact mockup
        // height (Kristin 2026-12-16), tall enough for the icon,
        // warning and both buttons without the excessive blank
        // of the old full-height open. A deliberate drag below
        // the close threshold still closes ([endDrag] runs first).
        val target = if (latestPackLimitOverlay) {
            latestPackLimitPx
        } else if (heightPx < (latestMidwayPx + latestFullPx) / 2f) {
            latestMidwayPx
        } else {
            latestFullPx
        }
        animateHeightTo(target, SNAP_DURATION_MS)
    }

    fun closePanel() {
        if (closing) return
        closing = true
        clearSearchQuery()
        animateHeightTo(0f, CLOSE_DURATION_MS) { onClose() }
    }

    /**
     * Round A — drag end: a release below the close threshold closes
     * the panel (animate to 0, then [onClose]); anything above snaps
     * to the nearest resting height. The threshold is half the midway
     * height ([shouldCloseOnDragEnd], unit-tested): a short downward
     * tug never closes by accident, a deliberate drag down does.
     * Declared after [closePanel] on purpose: a local fun may only
     * call local funs declared above it.
     */
    fun endDrag() {
        if (closing) return
        if (shouldCloseOnDragEnd(heightPx, latestMidwayPx)) {
            closePanel()
        } else {
            snapToNearest()
        }
    }

    // Enter: grow from 0 to midway.
    LaunchedEffect(Unit) {
        animateHeightTo(midwayPx, ENTER_DURATION_MS)
    }

    // Round 14 — if the space above grows while the panel is open (a reply chip
    // armed, an attachment staged), the ceiling drops: clamp the panel to it
    // instead of overflowing the screen.
    LaunchedEffect(fullPx) {
        if (heightPx > fullPx) heightPx = fullPx
    }

    // Too-many-packs overlay: open to the compact mockup height
    // so the icon, warning and both buttons fit without smushing
    // or a tall blank below them (Kristin 2026-12-16). This also
    // covers opening straight onto the sticker tab: the enter
    // animation above targets midway, this effect runs after it
    // and retargets to the compact height.
    val packLimitOverlay = stickerPackLimit != null &&
        selectedTab == EmojiPickerTab.STICKER
    LaunchedEffect(packLimitOverlay, packLimitPx) {
        if (packLimitOverlay && !closing) {
            animateHeightTo(packLimitPx, SNAP_DURATION_MS)
        }
    }

    // Round 15 — live GIF search, debounced (see [GifLiveSearchEffect]).
    GifLiveSearchEffect(query = searchQuery, selectedTab = selectedTab)

    val dragModifier = Modifier.pointerInput(Unit) {
        detectVerticalDragGestures(
            onVerticalDrag = { _, dragAmount ->
                panelAnimation?.cancel()
                // Round A — the lower clamp is 0 now, not MIN_HEIGHT_DP:
                // a drag down must be able to reach the close threshold.
                // No midway floor while the overlay is up either:
                // the drag must be able to reach the close
                // threshold, and [snapToNearest] returns the
                // panel to its compact height on any shorter release.
                heightPx = (heightPx - dragAmount).coerceIn(0f, latestFullPx)
            },
            onDragEnd = { endDrag() },
            onDragCancel = { endDrag() },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = PANEL_SIDE_MARGIN_DP.dp,
                end = PANEL_SIDE_MARGIN_DP.dp,
                bottom = PANEL_BOTTOM_MARGIN_DP.dp,
            )
            .height(with(density) { heightPx.toDp() })
            .clip(RoundedCornerShape(PANEL_CORNER_DP.dp))
            .background(pickerPanelColor(cs)),
    ) {
        PickerDragHandle(dragModifier)
        PickerSearchBar(
            selectedTab = selectedTab,
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            onSearchSubmit = ::submitSearch,
            onTabSelected = { tab ->
                // A fresh tab starts from a blank search (trending GIFs).
                clearSearchQuery()
                onTabSelected(tab)
            },
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Box(modifier = Modifier.weight(1f)) {
            PickerContent(
                selectedTab = selectedTab,
                drawerSessionKey = drawerSessionKey,
                query = searchQuery,
                packs = packs,
                onEmojiSelected = onEmojiSelected,
                onStickerSelected = onStickerSelected,
                onCustomStickerSelected = onCustomStickerSelected,
                onViewPack = onViewPack,
                onSharePack = onSharePack,
                onRemovePack = onRemovePack,
                onRenamePack = onRenamePack,
                onInactivePack = onInactivePack,
                onAddPackClick = onAddPackClick,
                onGifSelected = onGifSelected,
                keepOversizeGif = keepOversizeGif,
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (packLimitOverlay) {
                            Modifier.blur(22.dp)
                        } else {
                            Modifier
                        },
                    ),
            )
            if (packLimitOverlay) {
                StickerPackLimitOverlay(
                    onRemovePacks = { stickerPackLimit?.onRemovePacks?.invoke() },
                    onUpgradeToPro = { stickerPackLimit?.onUpgradeToPro?.invoke() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * Free with more than three installed sticker packs (Kristin
 * 2026-12-13): a glass overlay over the sticker
 * drawer's content — grid and bottom pack bar blurred behind
 * it, drag handle and search bar above staying clear (the
 * compact mockup keeps search visible; Kristin 2026-12-17
 * flagged the blur reading as the whole overlay). No pack
 * toggles/swaps —
 * the way out is removing packs down to three, or Relay Pro.
 * Spacing/sizing match Kristin's compact mockup
 * (2026-12-19): 42dp sticker icon, 16sp title, centred
 * 12sp/17sp body, two equal 46dp pill buttons with 13sp labels
 * and extra bottom breathing room. The drawer rests at
 * the compact [PACK_LIMIT_HEIGHT_DP] height for this overlay;
 * the column also scrolls and the buttons grow past 48dp, so
 * a large system font can never smush or clip them.
 */
@Composable
private fun StickerPackLimitOverlay(
    onRemovePacks: () -> Unit,
    onUpgradeToPro: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .background(pickerPanelColor(cs).copy(alpha = 0.72f))
            // Consume every tap so nothing behind the overlay
            // (stickers, pack bar) can be reached.
            .clickable(onClick = {}),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, top = 20.dp, end = 24.dp, bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_sticker),
                contentDescription = null,
                tint = cs.outline,
                modifier = Modifier.size(42.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.sticker_pack_limit_title),
                color = cs.outline,
                fontSize = 16.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.sticker_pack_limit_body),
                color = cs.onSurfaceVariant,
                style = RelayText.SystemNote.copy(fontSize = 12.sp, lineHeight = 17.sp),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
            Spacer(modifier = Modifier.height(20.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 46.dp)
                        .border(1.dp, cs.onSurface, RoundedCornerShape(50))
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onRemovePacks),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.sticker_pack_limit_remove),
                        color = cs.onSurface,
                        style = RelayText.ButtonText.copy(fontSize = 13.sp, lineHeight = 16.sp),
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 46.dp)
                        .clip(RoundedCornerShape(50))
                        .background(brandBlue())
                        .clickable(onClick = onUpgradeToPro),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.sticker_pack_limit_upgrade),
                        color = onBrandBlue(),
                        style = RelayText.ButtonText.copy(fontSize = 13.sp, lineHeight = 16.sp),
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp),
                    )
                }
            }
        }
    }
}

/**
 * Round 15 — live GIF search, debounced: typing searches once the user stops
 * for [GIF_LIVE_SEARCH_DEBOUNCE_MS], so there is no need to press enter. The
 * effect restarts on every keystroke (and tab change), so the delay only
 * completes after a pause. A query already submitted costs no extra API call;
 * a single character never searches live (it is never a useful GIF search —
 * enter still submits it immediately); clearing the field back to blank
 * returns to trending. Runs only on the GIF tab; the keyboard stays up —
 * only the explicit submit hides it.
 */
@Composable
private fun GifLiveSearchEffect(query: String, selectedTab: EmojiPickerTab) {
    LaunchedEffect(query, selectedTab) {
        if (selectedTab == EmojiPickerTab.GIF) {
            val candidate = query.trim()
            if (candidate.isEmpty() || candidate.length >= GIF_LIVE_SEARCH_MIN_CHARS) {
                delay(GIF_LIVE_SEARCH_DEBOUNCE_MS)
                if (candidate != GifSearchQuery.submittedQuery.value) {
                    GifSearchQuery.submit(candidate)
                }
            }
        }
    }
}

/**
 * Drag handle — the SAME 32x4dp pill as the app's other sheets (`RelaySheet`'s
 * `RelayDragHandle`), centred in a 24dp-tall hit area (10dp above and below the
 * pill, matching the sheet's 10dp top padding). The drag gesture lives on the
 * whole hit area, not just the 4dp pill.
 */
@Composable
private fun PickerDragHandle(dragModifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = dragModifier
            .fillMaxWidth()
            .height(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(32.dp)
                .height(4.dp)
                .background(cs.outline, RoundedCornerShape(2.dp)),
        )
    }
}

/**
 * Round 54 — the SHARED picker search bar: the composer's search field,
 * extracted so the "+" reaction picker ([ReactionEmojiPickerSheet]) uses
 * the exact same bar instead of its own ([RelaySearchField] was 36dp high
 * with 10dp corners then — visibly different from this 48dp pill; round 56
 * restyled it to the same pill). Same pill, same text, same behaviour in both
 * places: 48dp high, `surfaceVariant` fill, 24dp corners, `bodyLarge`
 * text in `onSurface` with an `onSurface` cursor, `onSurfaceVariant`
 * placeholder, `ImeAction.Search`, live filtering on every keystroke
 * (the emoji/sticker grids filter locally; GIF searches live, debounced
 * — [GifLiveSearchEffect]); enter submits. The field never requests
 * focus by itself, so opening either picker never summons the keyboard
 * — only an explicit tap on the field does.
 *
 * The magnifier sits at the LEFT of the field on every tab
 * (Kristin 2026-12-03). The ends are slots because the two
 * pickers differ there: the composer puts the three tab icons
 * on the right; the reaction picker (emoji-only, no tabs) puts
 * a clear button on the right, shown only while the query is
 * non-empty. The shared middle — the pill and the text field —
 * is identical.
 */
@Composable
fun EmojiPickerSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    onSearchSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(SEARCH_BAR_HEIGHT_DP.dp)
            // Same fill as the message input box (RelayTextField): the search
            // field is an input box too, so it reads as one.
            .background(cs.surfaceVariant, RoundedCornerShape(24.dp))
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Kristin 2026-12-03: magnifier at the LEFT of the search
        // field on every tab (emoji, GIF, sticker — and the
        // reaction picker's emoji search, same shared bar).
        Icon(
            painter = painterResource(R.drawable.ic_search),
            contentDescription = null,
            tint = cs.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 12.dp)
                .size(24.dp),
        )
        leadingContent?.invoke()
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
            cursorBrush = SolidColor(cs.onSurface),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
            decorationBox = { innerTextField ->
                Box {
                    if (query.isEmpty()) {
                        Text(
                            text = placeholder,
                            color = cs.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                        )
                    }
                    innerTextField()
                }
            },
        )
        trailingContent?.invoke()
    }
}

/**
 * Whether the fixed bottom pack bar shows: sticker tab only
 * (Kristin 2026-12-03 — the install plus moved from the search
 * bar into that bar's fixed left slot). Pure, so the gate is
 * unit-tested.
 */
internal fun pickerShowsStickerPackBar(tab: EmojiPickerTab): Boolean =
    tab == EmojiPickerTab.STICKER

/**
 * Round A — whether a drag release closes the panel: the height at
 * release is below [DRAG_CLOSE_FRACTION] of the midway height. Pure,
 * so the threshold is unit-tested without a composition.
 */
internal fun shouldCloseOnDragEnd(heightPx: Float, midwayPx: Float): Boolean =
    heightPx < midwayPx * DRAG_CLOSE_FRACTION

/**
 * Too-many-packs overlay resting height: Kristin's compact
 * mockup height, capped by the panel's full height on shorter
 * screens. Pure, so the cap is unit-tested.
 */
internal fun stickerPackLimitHeightPx(fullPx: Float, compactPx: Float): Float =
    minOf(fullPx, compactPx)

/** Round A — drag-close threshold: half the midway height. */
private const val DRAG_CLOSE_FRACTION = 0.5f

/**
 * Round A — the composer's plus button: a 40dp circle slot with
 * the message input bar's circled-plus icon
 * ([R.drawable.ic_add_circle_outline] — the composer's attach
 * glyph) opening the sticker-pack install flow. It lives in
 * the sticker tab's fixed bottom pack bar (Kristin
 * 2026-12-03), fixed at its left while the pack icons scroll
 * beside it.
 */
@Composable
fun PickerSearchAddButton(
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_add_circle_outline),
            contentDescription = stringResource(R.string.sticker_pack_add_description),
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * Search bar: an editable search field whose placeholder changes with
 * the tab, and the three tab icons on the right. Typing edits the
 * local text and, on the GIF tab, searches live once the user pauses
 * ([GifLiveSearchEffect]); enter submits immediately. The
 * emoji and sticker grids filter locally on the same text. The field never
 * requests focus by itself, so opening the panel never summons the keyboard
 * — only an explicit tap on the field does. The pill itself is the shared
 * [EmojiPickerSearchBar] — the reaction picker renders the same bar.
 *
 * The magnifier is at the left on every tab (Kristin
 * 2026-12-03); the sticker install plus lives in the sticker
 * tab's bottom pack bar, not here.
 */
@Composable
private fun PickerSearchBar(
    selectedTab: EmojiPickerTab,
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onTabSelected: (EmojiPickerTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    EmojiPickerSearchBar(
        query = query,
        onQueryChange = onQueryChange,
        placeholder = stringResource(selectedTab.labelRes),
        onSearchSubmit = onSearchSubmit,
        modifier = modifier,
        trailingContent = {
            PickerTabs(
                selectedTab = selectedTab,
                onTabSelected = onTabSelected,
            )
        },
    )
}

/**
 * The three tab icons, with a CIRCLE behind the active one that SLIDES to
 * whichever tab is tapped (animated offset, one tab width per step). Round 15
 * — the indicator is a true circle ([CircleShape]) filling the tab slot
 * ([TAB_SIZE_DP]): the 24dp icon sits inside it with 8dp of breathing room
 * on every side, tight around the icon the way Kristin's mockup shows it.
 * (The earlier rounded box was 40x44dp and read as shifted.)
 */
@Composable
private fun PickerTabs(
    selectedTab: EmojiPickerTab,
    onTabSelected: (EmojiPickerTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val indicatorOffset by animateDpAsState(
        targetValue = (selectedTab.ordinal * TAB_SIZE_DP).dp,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "pickerTabIndicator",
    )
    Box(
        modifier = modifier
            .width((EmojiPickerTab.entries.size * TAB_SIZE_DP).dp)
            .height(SEARCH_BAR_HEIGHT_DP.dp),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset(x = indicatorOffset)
                .size(TAB_SIZE_DP.dp)
                .background(
                    pickerTabIndicatorColor(cs),
                    CircleShape,
                ),
        )
        Row(
            modifier = Modifier.align(Alignment.Center),
        ) {
            EmojiPickerTab.entries.forEach { tab ->
                PickerTabButton(
                    tab = tab,
                    selected = tab == selectedTab,
                    onClick = { onTabSelected(tab) },
                )
            }
        }
    }
}

@Composable
private fun PickerTabButton(
    tab: EmojiPickerTab,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(TAB_SIZE_DP.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Tab
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(tab.iconRes),
            contentDescription = stringResource(tab.labelRes),
            tint = if (selected) cs.onSurface else cs.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * Content area: the grid for the active tab, filling the rest of the panel.
 * The search query filters the emoji and sticker grids LIVE as it is typed
 * (local data, no API cost); the GIF grid searches live too, debounced, via
 * [GifSearchQuery] ([GifLiveSearchEffect]).
 */
@Composable
private fun PickerContent(
    selectedTab: EmojiPickerTab,
    drawerSessionKey: Long,
    query: String,
    packs: List<StickerPack>,
    onEmojiSelected: (String) -> Unit,
    onStickerSelected: (String) -> Unit,
    onCustomStickerSelected: (StickerPack, StickerPackItem) -> Unit,
    onViewPack: (StickerPack) -> Unit,
    onSharePack: (StickerPack) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    onRenamePack: (StickerPack, String) -> Unit,
    onInactivePack: (StickerPack) -> Unit,
    onAddPackClick: (() -> Unit)?,
    onGifSelected: (String) -> Unit,
    keepOversizeGif: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
    ) {
        when (selectedTab) {
            EmojiPickerTab.EMOJI -> EmojiGrid(
                modifier = Modifier.fillMaxSize(),
                query = query,
                onEmojiSelected = onEmojiSelected,
                showRecents = true,
            )
            EmojiPickerTab.GIF -> GifGrid(
                modifier = Modifier.fillMaxSize(),
                onGifSelected = onGifSelected,
                keepOversizeGif = keepOversizeGif,
            )
            // Keyed per drawer open: reopening starts the grid
            // at Recently used / the first pack, while tab
            // switches inside this open keep the pack position.
            EmojiPickerTab.STICKER -> key(drawerSessionKey) {
                StickerGrid(
                    modifier = Modifier.fillMaxSize(),
                    query = query,
                    packs = packs,
                    onStickerSelected = onStickerSelected,
                    onCustomStickerSelected = onCustomStickerSelected,
                    onViewPack = onViewPack,
                    onSharePack = onSharePack,
                    onRemovePack = onRemovePack,
                    onRenamePack = onRenamePack,
                    onInactivePack = onInactivePack,
                    onAddPackClick = if (pickerShowsStickerPackBar(selectedTab)) {
                        onAddPackClick
                    } else {
                        null
                    },
                )
            }
        }
    }
}

/** One tab button, square. */
private const val TAB_SIZE_DP = 40

/** Search bar height — the tab cluster fills it so the indicator centres. */
private const val SEARCH_BAR_HEIGHT_DP = 48

/** Panel corner radius — fully rounded, like the rest of the app. */
private const val PANEL_CORNER_DP = 28

/** Side and bottom margins of the floating panel, as in Kristin's screenshot. */
private const val PANEL_SIDE_MARGIN_DP = 8
private const val PANEL_BOTTOM_MARGIN_DP = 8

/** Shortest the panel can be dragged (a search bar plus a sliver of grid). */
private const val MIN_HEIGHT_DP = 240

/** Resting heights: midway is half the space below the composer. */
private const val MIDWAY_FRACTION = 0.5f

/** Compact too-many-packs drawer height from Kristin's mockup. */
private const val PACK_LIMIT_HEIGHT_DP = 400

/** Full-height fallback before the header is measured (round 17). */
private const val FULL_FRACTION = 0.85f

/** Panel grow / snap / shrink durations. */
private const val ENTER_DURATION_MS = 300
private const val SNAP_DURATION_MS = 300
private const val CLOSE_DURATION_MS = 250
private const val GIF_LIVE_SEARCH_DEBOUNCE_MS = 500L
private const val GIF_LIVE_SEARCH_MIN_CHARS = 2
