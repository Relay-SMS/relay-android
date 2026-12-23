/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.runtime.saveable.Saver

/**
 * Kristin 2026-12-22 — the open Settings section must survive a trip to a
 * third-level screen (Safety call, Emergency, Backup, Categories…) and
 * back. It used to be plain `remember` state: navigating forward disposed
 * the Settings destination's composition, so Back from Safety call landed
 * on the Settings landing — two levels up instead of one, skipping the
 * Security & privacy sub-screen the user came from.
 *
 * [rememberSaveable][androidx.compose.runtime.saveable.rememberSaveable]
 * with this saver keeps the section in the Settings back-stack entry's
 * saved state, so returning restores exactly the sub-screen that opened
 * the third-level screen. The section is saved by name (empty string for
 * the landing); an unknown name — a section renamed or removed by a newer
 * build — restores to the landing instead of crashing.
 */
internal val settingsSectionSaver: Saver<SettingsSection?, String> = Saver(
    save = { section -> section?.name ?: "" },
    restore = { name -> settingsSectionFromSavedName(name) },
)

/** Restores a saved section name; null/empty/unknown means the landing. */
internal fun settingsSectionFromSavedName(name: String?): SettingsSection? =
    SettingsSection.entries.firstOrNull { it.name == name }
