/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Catalog slug of the built-in Relay Mix pack (Kristin 2026-12-14). */
internal const val RELAY_MIX_SLUG = "relay-mix"

/** Display title of the built-in pack; the same in every locale. */
internal const val RELAY_MIX_TITLE = "Relay Mix"

/**
 * Whether the built-in Relay Mix section shows: installed
 * (the default) and no real installed file pack already
 * carries the title — a downloaded / received Relay Mix
 * replaces the built-in section instead of duplicating it.
 * Pure, unit-tested.
 */
internal fun builtinRelayMixVisible(
    builtinInstalled: Boolean,
    installedPackTitles: Collection<String>,
): Boolean = builtinInstalled &&
    installedPackTitles.none { it.equals(RELAY_MIX_TITLE, ignoreCase = true) }

/**
 * The installed-pack count the Free limit sees: every file
 * pack, plus the built-in Relay Mix while it is visible, so
 * removing it frees one of the three Free slots (Kristin
 * 2026-12-14). Pure, unit-tested.
 */
internal fun stickerPackCountForLimit(
    installedPackCount: Int,
    builtinVisible: Boolean,
): Int = installedPackCount + if (builtinVisible) 1 else 0

/**
 * Where the synthetic Relay Mix row slots into a title
 * sequence: alphabetical, case-insensitive, the same
 * placement the picker grid gives the built-in section.
 * Pure, unit-tested.
 */
internal fun relayMixInsertIndex(packTitles: List<String>): Int {
    val index = packTitles.indexOfFirst {
        String.CASE_INSENSITIVE_ORDER.compare(it, RELAY_MIX_TITLE) > 0
    }
    return if (index < 0) packTitles.size else index
}

/**
 * Where Relay Mix sits once the user drag-reorders it in
 * Manage → Installed (Kristin 2026-12-14): [afterPackId] null
 * = never reordered (alphabetical, as before), empty = dragged
 * to the top, otherwise directly below that pack. Anchoring
 * to the pack above keeps the spot when other packs come and
 * go; if that pack is removed, placement falls back to
 * alphabetical. Pure, unit-tested.
 */
internal fun relayMixInsertIndex(
    packIds: List<String>,
    packTitles: List<String>,
    afterPackId: String?,
): Int = when {
    afterPackId == null -> relayMixInsertIndex(packTitles)
    afterPackId.isEmpty() -> 0
    else -> {
        val anchor = packIds.indexOf(afterPackId)
        if (anchor >= 0) anchor + 1 else relayMixInsertIndex(packTitles)
    }
}

/**
 * The built-in Relay Mix pack's installed state (Kristin
 * 2026-12-14): installed by default, removable from the
 * manage screen's Installed tab so Free users can free one
 * of their three pack slots, and reinstallable from the
 * Discover tab's Relay Mix entry — restoring it is a local
 * state flip, never a download, because the artwork ships
 * in the app. Its own small SharedPreferences file. The
 * installed on/off choice stays per-device (a linked tablet
 * keeps its own); the drag-reordered position syncs with
 * the installed pack order, so moving Relay Mix on the
 * desktop or tablet moves it on the phone too.
 *
 * The flow is process-wide (companion), so the picker grid,
 * the manage screen, and the ViewModel all observe the same
 * value whichever instance they built; the first instance
 * seeds it from disk.
 */
@Singleton
class BuiltinStickerPackStore @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        synchronized(lock) {
            if (!seeded) {
                mutableInstalled.value = prefs.getBoolean(KEY_INSTALLED, true)
                mutablePosition.value = prefs.getString(KEY_POSITION, null)
                seeded = true
            }
        }
    }

    /** True while Relay Mix counts as installed (the default). */
    val installed: StateFlow<Boolean> = mutableInstalled.asStateFlow()

    /** Installs or removes the built-in pack; persists at once. */
    fun setInstalled(installed: Boolean) {
        prefs.edit().putBoolean(KEY_INSTALLED, installed).apply()
        mutableInstalled.value = installed
    }

    /**
     * Drag-reordered spot among the packs: null = never
     * reordered, empty = top, otherwise the pack id above it.
     */
    val position: StateFlow<String?> = mutablePosition.asStateFlow()

    /** Persists a drag-reordered spot ("" = top, else pack id above). */
    fun setPosition(afterPackId: String) {
        prefs.edit().putString(KEY_POSITION, afterPackId).apply()
        mutablePosition.value = afterPackId
    }

    private companion object {
        const val PREFS_NAME = "builtin_sticker_pack"
        const val KEY_INSTALLED = "relay_mix_installed"
        const val KEY_POSITION = "relay_mix_position"
        val lock = Any()
        var seeded = false
        val mutableInstalled = MutableStateFlow(true)
        val mutablePosition = MutableStateFlow<String?>(null)
    }
}
