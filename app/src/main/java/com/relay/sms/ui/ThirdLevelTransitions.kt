/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut

/**
 * Kristin 2026-12-22 — third-level Settings screens zoom in from the
 * center instead of sliding in from the left. The path to them already
 * slid twice (conversation list → Settings landing → section sub-screen),
 * so a third left-slide read as endless sideways levels. A center zoom
 * marks the deeper level as a different kind of step.
 *
 * The levels, as audited 2026-12-22:
 *  - Level 1: the conversation list.
 *  - Level 2 (slide, unchanged): the Settings landing, its section
 *    sub-screens, and the screens the landing opens directly (Relay Pro,
 *    Linked devices, Encryption, Advanced, Help, About).
 *  - Level 3 (zoom): everything a section sub-screen or a level-2 screen
 *    opens — Safety call, Emergency, Emergency setup, Blocked, Backup,
 *    Migration, Categories (from Appearance), Diagnostics (from Sending,
 *    inside Settings), Error log (from Advanced), License (from About).
 *    Emergency setup → Safety call is level 4 and keeps the same zoom.
 *
 * Blocked and Categories are also reachable from the conversation list,
 * where they are level 2: they zoom only when opened from Settings
 * ([thirdLevelEnterFromSettings] / [thirdLevelPopExitToSettings]).
 */

/** Duration of the center zoom, in milliseconds. */
internal const val THIRD_LEVEL_TRANSITION_MS = 250

/** The third-level screen entering: grows from the center while fading in. */
internal val zoomFromCenterEnter: EnterTransition =
    scaleIn(
        initialScale = 0.92f,
        animationSpec = tween(THIRD_LEVEL_TRANSITION_MS, easing = FastOutSlowInEasing),
    ) + fadeIn(animationSpec = tween(THIRD_LEVEL_TRANSITION_MS))

/** The third-level screen leaving on Back: shrinks back toward the center. */
internal val zoomToCenterPopExit: ExitTransition =
    scaleOut(
        targetScale = 0.92f,
        animationSpec = tween(THIRD_LEVEL_TRANSITION_MS, easing = FastOutSlowInEasing),
    ) + fadeOut(animationSpec = tween(THIRD_LEVEL_TRANSITION_MS))

/** The screen underneath while a third-level screen zooms in over it. */
internal val zoomUnderExit: ExitTransition =
    scaleOut(
        targetScale = 0.96f,
        animationSpec = tween(THIRD_LEVEL_TRANSITION_MS, easing = FastOutSlowInEasing),
    ) + fadeOut(animationSpec = tween(THIRD_LEVEL_TRANSITION_MS))

/** The screen underneath coming back when the third-level screen pops. */
internal val zoomUnderPopEnter: EnterTransition =
    scaleIn(
        initialScale = 0.96f,
        animationSpec = tween(THIRD_LEVEL_TRANSITION_MS, easing = FastOutSlowInEasing),
    ) + fadeIn(animationSpec = tween(THIRD_LEVEL_TRANSITION_MS))

/**
 * Route simple names of the third-level destinations. Matched on the
 * simple name, never `contains`: `ProLicense` contains "License" but is
 * a level-2 screen that keeps its slide.
 */
private val THIRD_LEVEL_ROUTE_NAMES = setOf(
    "SafetyCallSetup",
    "Emergency",
    "EmergencySetup",
    "Blocked",
    "Backup",
    "Migration",
    "CustomCategories",
    "ErrorLog",
    "License",
)

/** The simple destination name of a type-safe route pattern, or null. */
internal fun routeSimpleName(route: String?): String? =
    route?.substringAfterLast('.')?.substringBefore('?')?.substringBefore('/')

/** Whether [route] is a third-level Settings destination. */
internal fun isThirdLevelSettingsRoute(route: String?): Boolean =
    routeSimpleName(route) in THIRD_LEVEL_ROUTE_NAMES

/**
 * Enter transition for a screen that is third-level only from Settings
 * (Blocked, Categories): zoom from Settings, [fallback] from elsewhere.
 */
internal fun thirdLevelEnterFromSettings(
    initialRoute: String?,
    fallback: EnterTransition,
): EnterTransition =
    if (routeSimpleName(initialRoute) == "Settings") zoomFromCenterEnter else fallback

/** Pop-exit mirror of [thirdLevelEnterFromSettings]. */
internal fun thirdLevelPopExitToSettings(
    targetRoute: String?,
    fallback: ExitTransition,
): ExitTransition =
    if (routeSimpleName(targetRoute) == "Settings") zoomToCenterPopExit else fallback

/**
 * Exit transition for a level-2 screen: recede under a third-level
 * screen, [fallback] for any other forward navigation.
 */
internal fun underThirdLevelExit(
    targetRoute: String?,
    fallback: ExitTransition,
): ExitTransition =
    if (isThirdLevelSettingsRoute(targetRoute)) zoomUnderExit else fallback

/** Pop-enter mirror of [underThirdLevelExit]. */
internal fun underThirdLevelPopEnter(
    initialRoute: String?,
    fallback: EnterTransition,
): EnterTransition =
    if (isThirdLevelSettingsRoute(initialRoute)) zoomUnderPopEnter else fallback
