/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.relay.sms.R
import com.relay.sms.ui.theme.RelayText
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Recently used emoji / stickers / GIFs in the composer picker
 * (Kristin 2026-12-13): one row at the top of each tab, most recent
 * first, capped per kind, with a 3-dot menu whose single item
 * clears the row. Its own small DataStore, the same pattern as
 * [EmojiPickerTabStore]. Emoji/GIF recents stay local; STICKER
 * recents sync through the hub (Kristin 2026-12-19: tablet and
 * desktop show the phone's row) — the list carries a write
 * marker ([StickerRecentsState.updatedAt]) and the newest write
 * wins, like the maps-provider sync. A pre-sync list has marker
 * 0, so the hub's row wins the first sync on every device.
 *
 * GIFs store SLUGS ONLY, never media URLs: Klipy's rules forbid
 * storing media URLs or caching media, so the row re-fetches fresh
 * URLs through the Items API every time the tab opens, exactly
 * like trending/search fetch fresh.
 */

/** Row caps: one horizontally scrolling row per tab. */
internal const val MAX_RECENT_EMOJIS = 24
internal const val MAX_RECENT_STICKERS = 16
internal const val MAX_RECENT_GIFS = 12

/**
 * One recent sticker. A null [packId] is the built-in Relay
 * Mix pack, identified by its sticker [file] (`1.webp`..
 * `96.webp` — every Relay Mix sticker maps to the same emoji,
 * so the emoji alone cannot identify one); a custom sticker
 * is identified by its pack + file, with the emoji kept for
 * the label. The pre-2026-12-21 built-in shape (no file, the
 * old Twemoji emoji alone) is dropped on decode/apply: those
 * stickers no longer exist.
 */
data class StickerRecent(
    val packId: String?,
    val file: String?,
    val emoji: String,
) {
    val key: String
        get() = if (packId == null) "builtin:$file" else "$packId/$file"

    /** The current shape: a pack sticker, or a Relay Mix file. */
    val isCurrentShape: Boolean
        get() = when {
            packId != null -> file != null
            else -> isBuiltinRelayMixFile(file)
        }
}

/** True for a built-in Relay Mix sticker file name (`1.webp`..`96.webp`). */
internal fun isBuiltinRelayMixFile(file: String?): Boolean {
    val number = file?.removeSuffix(".webp")?.toIntOrNull() ?: return false
    return file == "$number.webp" && number in 1..96
}

/**
 * The sticker-recents list plus its last-write marker (epoch
 * millis; 0 for a list written before recents synced). The
 * marker is the sync rule: a frame with a newer marker replaces
 * the list, an older one is stale and dropped, and the hub wins
 * a tie.
 */
data class StickerRecentsState(
    val recents: List<StickerRecent> = emptyList(),
    val updatedAt: Long = 0L,
)

/** Move [item] to the front, deduped by [keyOf], capped. Pure. */
internal fun <T> prependRecent(
    list: List<T>,
    item: T,
    cap: Int,
    keyOf: (T) -> String,
): List<T> = (listOf(item) + list.filter { keyOf(it) != keyOf(item) }).take(cap)

private val Context.pickerRecentsDataStore by preferencesDataStore(name = "picker_recents")

@Singleton
class PickerRecentsStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val dataStore: DataStore<Preferences> = context.pickerRecentsDataStore

    val emojiRecents: Flow<List<String>> = dataStore.data
        .map { prefs ->
            prefs[KEY_EMOJI].decodeLines()
                .filterNot { isExcludedCoupleEmoji(it) }
                .take(MAX_RECENT_EMOJIS)
        }
        .catch { emit(emptyList()) }

    /** The sticker list with its sync write marker. */
    val stickerRecentsState: Flow<StickerRecentsState> = dataStore.data
        .map { prefs ->
            StickerRecentsState(
                recents = prefs[KEY_STICKER].decodeLines()
                    .mapNotNull { decodeStickerRecent(it) }
                    .distinctBy { it.key }
                    .take(MAX_RECENT_STICKERS),
                updatedAt = prefs[KEY_STICKER_UPDATED_AT] ?: 0L,
            )
        }
        .catch { emit(StickerRecentsState()) }

    val stickerRecents: Flow<List<StickerRecent>> =
        stickerRecentsState.map { it.recents }

    /** Recent GIF slugs only — never URLs (see the header note). */
    val gifRecents: Flow<List<String>> = dataStore.data
        .map { prefs -> prefs[KEY_GIF].decodeLines().take(MAX_RECENT_GIFS) }
        .catch { emit(emptyList()) }

    suspend fun recordEmoji(emoji: String) {
        if (isExcludedCoupleEmoji(emoji)) return
        editList(KEY_EMOJI) { current ->
            prependRecent(
                current.filterNot { isExcludedCoupleEmoji(it) },
                emoji,
                MAX_RECENT_EMOJIS,
            ) { it }
        }
    }

    suspend fun recordSticker(recent: StickerRecent) {
        if (!recent.isCurrentShape) return
        runCatching {
            dataStore.edit { prefs ->
                val current = prefs[KEY_STICKER].decodeLines()
                    .mapNotNull { decodeStickerRecent(it) }
                val updated = prependRecent(current, recent, MAX_RECENT_STICKERS) { it.key }
                prefs[KEY_STICKER] = updated.joinToString(DELIMITER) { encodeStickerRecent(it) }
                prefs[KEY_STICKER_UPDATED_AT] = nextMarker(prefs[KEY_STICKER_UPDATED_AT])
            }
        }
    }

    /**
     * Applies a synced sticker-recents list (hub → this device,
     * or a linked device's write-back on the hub). Last write
     * wins: a marker older than the stored one is stale and
     * refused; [hubWinsTie] decides an equal marker (true when
     * the frame came FROM the hub, false on the hub itself, so a
     * linked device's pre-sync list can never clear the phone's
     * row). Returns whether the list landed.
     */
    suspend fun replaceStickersFromSync(
        recents: List<StickerRecent>,
        updatedAt: Long,
        hubWinsTie: Boolean,
    ): Boolean {
        var applied = false
        runCatching {
            dataStore.edit { prefs ->
                val localMarker = prefs[KEY_STICKER_UPDATED_AT] ?: 0L
                val local = prefs[KEY_STICKER].decodeLines()
                    .mapNotNull { decodeStickerRecent(it) }
                val incoming = recents.filter { it.isCurrentShape }
                    .distinctBy { it.key }.take(MAX_RECENT_STICKERS)
                applied = when {
                    updatedAt > localMarker -> true
                    updatedAt == localMarker && hubWinsTie -> true
                    updatedAt == localMarker && incoming == local -> true
                    else -> false
                }
                if (applied) {
                    prefs[KEY_STICKER] =
                        incoming.joinToString(DELIMITER) { encodeStickerRecent(it) }
                    prefs[KEY_STICKER_UPDATED_AT] = updatedAt
                }
            }
        }
        return applied
    }

    suspend fun recordGif(slug: String) {
        editList(KEY_GIF) { current ->
            prependRecent(current, slug, MAX_RECENT_GIFS) { it }
        }
    }

    suspend fun clearEmojis() = editList(KEY_EMOJI) { emptyList() }

    suspend fun clearStickers() {
        runCatching {
            dataStore.edit { prefs ->
                prefs[KEY_STICKER] = ""
                prefs[KEY_STICKER_UPDATED_AT] = nextMarker(prefs[KEY_STICKER_UPDATED_AT])
            }
        }
    }

    suspend fun clearGifs() = editList(KEY_GIF) { emptyList() }

    private suspend fun editList(
        key: Preferences.Key<String>,
        update: (List<String>) -> List<String>,
    ) {
        runCatching {
            dataStore.edit { prefs ->
                prefs[key] = update(prefs[key].decodeLines()).joinToString(DELIMITER)
            }
        }
    }

    companion object {
        private val KEY_EMOJI = stringPreferencesKey("recents.emoji")
        private val KEY_STICKER = stringPreferencesKey("recents.sticker")
        private val KEY_STICKER_UPDATED_AT =
            longPreferencesKey("recents.sticker.updated_at")
        private val KEY_GIF = stringPreferencesKey("recents.gif")
        private const val DELIMITER = "\n"

        /** A write marker strictly newer than [previous], even within one millisecond. */
        private fun nextMarker(previous: Long?): Long =
            maxOf(System.currentTimeMillis(), (previous ?: 0L) + 1L)
    }
}

private fun String?.decodeLines(): List<String> =
    this?.split("\n")?.filter { it.isNotBlank() } ?: emptyList()

/** `packId<TAB>file<TAB>emoji`; built-in stickers leave the pack id empty. */
internal fun encodeStickerRecent(recent: StickerRecent): String =
    listOf(recent.packId ?: "", recent.file ?: "", recent.emoji).joinToString("\t")

internal fun decodeStickerRecent(line: String): StickerRecent? {
    val parts = line.split("\t")
    if (parts.size != 3 || parts[2].isBlank()) return null
    val packId = parts[0].takeIf { it.isNotBlank() }
    val file = parts[1].takeIf { it.isNotBlank() }
    val recent = StickerRecent(packId = packId, file = file, emoji = parts[2])
    // Drops the old emoji-only built-in recents (no file) and
    // any half-set pack shape; see [StickerRecent].
    return recent.takeIf { it.isCurrentShape }
}

/**
 * The recents header shared by the three tabs: "Recently used" in
 * the section-header style, with the pack rows' 3-dot icon at the
 * right end opening a tiny one-item menu (trash icon + "Clear
 * recents"), in the standard menu shape ([PackMenu]).
 */
@Composable
internal fun PickerRecentsHeader(
    headerStart: androidx.compose.ui.unit.Dp,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = headerStart, end = 4.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.picker_recently_used),
            style = RelayText.SectionHeader,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Box {
            IconButton(
                onClick = { menuOpen = true },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert_tall),
                    contentDescription = stringResource(R.string.picker_recently_used),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_trash),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    text = { Text(stringResource(R.string.picker_clear_recents)) },
                    onClick = {
                        menuOpen = false
                        onClear()
                    },
                )
            }
        }
    }
}
