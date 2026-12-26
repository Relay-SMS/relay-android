/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.splash

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.theme.BrandBlue

/**
 * The static Relay mark shown during the cold-start loading window
 * (settings read + one-shot database repair) on normal opens —
 * after onboarding is complete.
 *
 * Kristin 2026-12-25 — on first open the static loading logo sat in
 * front of the smaller onboarding Lottie (two logos in a row, the
 * second one smaller). She asked for no static logo there for
 * onboarding, and the normal loading logo once onboarding is done.
 * The OS splash icon cannot be conditional — the system resolves
 * `windowSplashScreenAnimatedIcon` from the static manifest theme
 * before any app code runs — so the themes now use the transparent
 * icon for everyone and this composable draws the same static mark
 * (`ic_splash_logo`, same 288 dp box the system splash used, so
 * the mark keeps its size) in Compose, where the onboarding state
 * is known synchronously via `SplashShownStore`.
 *
 * It is static, not the Lottie: round 62 found the animated version
 * effectively never played (the loading window is shorter than the
 * async Lottie composition load), which is why the static mark is
 * the normal loading logo. A vector painter renders on the first
 * frame — but Kristin reported 2026-12-26 that after onboarding no
 * logo showed at all while the app loaded a bit: the plain OS
 * splash (transparent icon) covers process start, and the Compose
 * loading window can end before its first frame is ever presented,
 * so the mark was composed and retired unseen. The gate therefore
 * holds the logo for [LOADING_LOGO_MIN_DISPLAY_MS] once it is
 * eligible (see [shouldShowLoadingLogo]), restoring the presence
 * the OS splash icon used to give normal opens.
 *
 * Tint follows the effective surface (brand blue on light, white
 * on dark — the same pair as the light/night splash drawables),
 * not the system uiMode, so an in-app appearance override cannot
 * put a white mark on a light surface or vice versa.
 *
 * It never appears before/during onboarding (see
 * [shouldShowLoadingLogo]): the loading screen there stays a plain
 * surface background, and the onboarding intro/steps follow.
 */
@Composable
fun LoadingLogo() {
    val surface = MaterialTheme.colorScheme.surface
    val isDarkSurface = surfaceLuminance(surface.red, surface.green, surface.blue) < 0.5f
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surface),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_splash_logo),
            contentDescription = null,
            tint = if (isDarkSurface) Color.White else BrandBlue,
            modifier = Modifier
                .size(STATIC_LOGO_BOX_DP.dp)
                .semantics { testTag = LOADING_LOGO_TAG },
        )
    }
}

/**
 * Whether the loading screen shows the static logo: onboarding
 * complete AND the first-open intro already shown AND (the app is
 * still loading OR the minimum display hold has not elapsed). The
 * intro check is belt-and-braces (completing onboarding implies
 * it) so a partial reset can never put the static mark in front
 * of the Lottie intro. The hold exists because the Compose
 * loading window can finish before its first frame presents —
 * without it the logo is never actually seen on a normal open
 * (Kristin 2026-12-26). It only ever extends the logo on opens
 * that were already eligible; before/during onboarding the
 * eligibility checks keep the plain background however long the
 * hold runs, and completing onboarding mid-session cannot flash
 * the logo because the hold elapsed long before. Pure and tested
 * on JVM ([LoadingLogoTest]).
 */
internal fun shouldShowLoadingLogo(
    isLoading: Boolean,
    onboardingCompleted: Boolean,
    splashAlreadyShown: Boolean,
    minDisplayElapsed: Boolean,
): Boolean =
    onboardingCompleted && splashAlreadyShown && (isLoading || !minDisplayElapsed)

/**
 * Minimum time the static logo stays up on an eligible open,
 * counted from its first presented frame. Long enough to register
 * as the normal loading logo, short enough not to feel like a
 * delay added to every cold start.
 */
internal const val LOADING_LOGO_MIN_DISPLAY_MS = 700L

/** Same box the OS splash used for `ic_splash_logo` (288 dp). */
internal const val STATIC_LOGO_BOX_DP = 288

internal const val LOADING_LOGO_TAG = "loading_logo"
