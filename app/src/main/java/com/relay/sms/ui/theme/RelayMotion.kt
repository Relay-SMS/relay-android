/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring

/**
 * Relay's motion tokens (Kristin 2026-12-26): Material 3's **standard**
 * motion scheme, not expressive. Spatial springs move, resize, rotate or
 * scale something on screen and settle with minimal overshoot; effects
 * springs animate colour and opacity and never overshoot.
 *
 * Material3 1.4 keeps its own `MotionScheme` internal, so Relay mirrors the
 * published standard token values here in its own file (own-code rule) and
 * every custom animation reads these instead of inventing a tween or spring
 * at the call site. Material components already use the standard scheme by
 * default through [RelayTheme]'s plain `MaterialTheme`.
 *
 * Speed follows element size, per the Material guidance: fast for small
 * components (bubble and button presses, menus, pills), default for partial
 * screen movement (panels, banners, expandable sections), slow for
 * full-screen movement. Functional timing is deliberately not motion:
 * the emergency hold progress, typing/recording/shimmer loops, the splash
 * Lottie and keyboard-synced panel heights keep their own timing.
 */
object RelayMotion {
    /** Small spatial movement: presses, tab indicators, menu scale. */
    fun <T> fastSpatial(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_SPATIAL_DAMPING,
        stiffness = FAST_SPATIAL_STIFFNESS,
    )

    /** Partial-screen spatial movement: panels, banners, sections. */
    fun <T> defaultSpatial(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_SPATIAL_DAMPING,
        stiffness = DEFAULT_SPATIAL_STIFFNESS,
    )

    /** Full-screen spatial movement: navigation slides and zooms. */
    fun <T> slowSpatial(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_SPATIAL_DAMPING,
        stiffness = SLOW_SPATIAL_STIFFNESS,
    )

    /** Small effects: pill and tab colours, press-adjacent fades. */
    fun <T> fastEffects(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_EFFECTS_DAMPING,
        stiffness = FAST_EFFECTS_STIFFNESS,
    )

    /** Partial-screen effects: scrims, section and completion fades. */
    fun <T> defaultEffects(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_EFFECTS_DAMPING,
        stiffness = DEFAULT_EFFECTS_STIFFNESS,
    )

    /** Full-screen effects: navigation and onboarding fades. */
    fun <T> slowEffects(): FiniteAnimationSpec<T> = spring(
        dampingRatio = STANDARD_EFFECTS_DAMPING,
        stiffness = SLOW_EFFECTS_STIFFNESS,
    )

    // Material 3 standard motion token values (m3.material.io/styles/motion):
    // spatial damping 0.9 at every speed (minimal overshoot, unlike the
    // expressive scheme's bounce), effects damping 1.0 (critically damped,
    // no overshoot in colour or opacity).
    internal const val STANDARD_SPATIAL_DAMPING = 0.9f
    internal const val STANDARD_EFFECTS_DAMPING = 1.0f
    internal const val FAST_SPATIAL_STIFFNESS = 1400f
    internal const val DEFAULT_SPATIAL_STIFFNESS = 700f
    internal const val SLOW_SPATIAL_STIFFNESS = 300f
    internal const val FAST_EFFECTS_STIFFNESS = 3800f
    internal const val DEFAULT_EFFECTS_STIFFNESS = 1600f
    internal const val SLOW_EFFECTS_STIFFNESS = 800f
}

/** True when [spec] is a spring with exactly [damping] and [stiffness]. */
internal fun FiniteAnimationSpec<*>.isSpringWith(damping: Float, stiffness: Float): Boolean =
    this is SpringSpec<*> && dampingRatio == damping && this.stiffness == stiffness
