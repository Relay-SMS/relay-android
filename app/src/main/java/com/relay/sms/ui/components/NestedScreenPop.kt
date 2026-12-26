/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.relay.sms.ui.theme.RelayMotion

private const val NESTED_POP_START_SCALE = 0.94f

/**
 * The standard centre pop for a nested full screen (Kristin
 * 2026-12-13): instead of snapping in — or sliding in from the
 * right like a nav push — the screen fades in while scaling up
 * from 94% around the centre of the display, Material's
 * fade-through pattern, and reverses on the way back. The
 * parent screen stays composed underneath (its scroll and
 * state survive the round trip); this screen paints an opaque
 * surface over it, so the crossfade never shows two screens'
 * text through each other.
 *
 * The caller keeps the last shown content around while
 * [visible] flips false, so the exit animation still has a
 * screen to shrink away.
 */
@Composable
fun NestedScreenPop(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(animationSpec = RelayMotion.defaultEffects()) +
            scaleIn(
                initialScale = NESTED_POP_START_SCALE,
                animationSpec = RelayMotion.defaultSpatial(),
            ),
        exit = fadeOut(animationSpec = RelayMotion.defaultEffects()) +
            scaleOut(
                targetScale = NESTED_POP_START_SCALE,
                animationSpec = RelayMotion.defaultSpatial(),
            ),
        label = "nestedScreenPop",
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface),
        ) {
            content()
        }
    }
}
