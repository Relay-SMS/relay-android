/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import android.content.Context
import android.content.SharedPreferences

/**
 * Round 58 — the loading-logo swap: whether the first-open intro has
 * already been shown, readable SYNCHRONOUSLY at cold start.
 *
 * The DataStore flag (`AdvancedSettings.splashShown`) is the source of
 * truth, but reading it is async — and the loading window IS that read
 * (plus the one-shot database repair). To decide, before the first
 * frame, whether the loading screen may show the animated logo,
 * `MainActivity` needs the answer without waiting: this tiny
 * SharedPreferences mirror gives it.
 *
 * Written by `MainActivity`'s settings sync once the DataStore flags
 * are observed — on every cold start it re-syncs the mirror, and the
 * live gate state heals from the same emission, so a diverged mirror
 * no longer costs a plain loading screen. Writes use `commit()`, not
 * `apply()`: Kristin reported 2026-12-26 that after onboarding the
 * loading logo never showed, and an `apply()` lost to process death
 * (swiping the app away right after completing onboarding) is one
 * way the mirror stays `false`. The file is two booleans, so the
 * synchronous write is negligible. `SplashViewModel.markShown` only
 * writes the DataStore flag; it does not touch this mirror.
 *
 * Kristin 2026-12-25 — the same mirror also carries
 * `AdvancedSettings.onboardingSetupCompleted` ([isOnboardingCompleted]):
 * the static loading logo must not show before/during onboarding
 * (it sat in front of the smaller onboarding Lottie), only on
 * normal opens once onboarding is done. The OS splash icon cannot
 * be conditional, so it is transparent and `LoadingLogo` draws the
 * static mark in Compose — which needs this answer synchronously,
 * before the first frame, exactly like [isShown]. `MainActivity`
 * re-syncs it from every settings emission, so completing (or
 * resetting) onboarding is reflected on the next cold start. On
 * the first launch after this mirror ships, existing users have
 * no value yet; the sync heals the live gate during that same
 * loading window, so they still get the logo on that open.
 *
 * The mirror is cleared wherever the DataStore flag is reset to
 * `false` — "Reset all settings" and "Delete my data" (both
 * sessions) — via [clear]: without that, a reset would show the
 * loading logo and then the first-open intro back to back (a double
 * logo).
 *
 * It lives in the data module, next to the settings persistence,
 * because `PanicService` (data) must clear it. The primary
 * constructor takes the [SharedPreferences] itself (like
 * [ViewerChoiceStore] takes its DataStore) so plain-JVM tests can
 * pass a fake.
 */
class SplashShownStore(private val prefs: SharedPreferences) {

    companion object {
        /** Preferences file for the splash-shown mirror. */
        const val PREFS_NAME: String = "splash-shown"

        /** The mirror of `AdvancedSettings.splashShown` inside [PREFS_NAME]. */
        const val KEY_SHOWN: String = "shown"

        /** The mirror of `AdvancedSettings.onboardingSetupCompleted`. */
        const val KEY_ONBOARDING_COMPLETED: String = "onboarding-completed"

        /**
         * Clears the mirror without an instance — the reset paths
         * ("Reset all settings", "Delete my data") do not hold a
         * store, they just need the flag gone.
         */
        fun clear(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_SHOWN).remove(KEY_ONBOARDING_COMPLETED).apply()
        }
    }

    /** Whether the first-open intro has already been shown. */
    val isShown: Boolean
        get() = prefs.getBoolean(KEY_SHOWN, false)

    /** Records that the first-open intro has been shown. */
    fun setShown() {
        prefs.edit().putBoolean(KEY_SHOWN, true).commit()
    }

    /** Whether onboarding has been completed (see class doc). */
    val isOnboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)

    /** Records the onboarding-completed state from settings. */
    fun setOnboardingCompleted(completed: Boolean) {
        prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, completed).commit()
    }

    /** Forgets the flags — the next launch is a first open again. */
    fun clear() {
        prefs.edit().remove(KEY_SHOWN).remove(KEY_ONBOARDING_COMPLETED).apply()
    }
}
