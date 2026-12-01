/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.relay.sms.ui.theme.ConversationBackground
import java.io.File

/**
 * Round 71 (item 15) — the thread's message-list background: the
 * conversation's custom background drawn behind the messages, or
 * nothing (the theme background shows through) when there is none.
 *
 * Round 72 — it now covers the WHOLE thread: the caller places
 * this behind the Scaffold (see `ThreadScreen`), so the header
 * and the composer float over it too, with their own glass
 * (see [GlassBarBackground]) instead of their old surfaces.
 *
 * An image is drawn cropped to fill, with the dimming overlay on
 * top of it and under the bubbles (see [ConversationBackground
 * .overlayAlpha]: dark mode dims more, light mode less; the stored
 * brightness, or the per-theme default, drives the opacity). The
 * bubbles are opaque, so the text inside them is unaffected; the
 * overlay is for the date separators and system text that sit
 * directly on the background. A solid colour needs no overlay and
 * renders as-is. A missing image file (deleted outside the app)
 * renders as the default background, never a crash or a blank.
 *
 * Dark mode is read off the theme scheme's background luminance,
 * not `isSystemInDarkTheme()`: the user can force light/dark in
 * Settings ([ThemeMode]), and the scheme is what the thread
 * actually shows.
 */
@Composable
fun ThreadBackground(
    background: ConversationBackground?,
    imageFile: File?,
    modifier: Modifier = Modifier,
) {
    if (background == null || background.isDefault) return
    if (background.colorArgb != null) {
        Box(modifier = modifier.background(Color(background.colorArgb)))
        return
    }
    val file = imageFile ?: return
    if (!file.exists()) return
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val alpha = background.overlayAlpha(isDark)
    val overlayColor = background.overlayColor(isDark)
    Box(modifier = modifier) {
        AsyncImage(
            model = file,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (alpha != null && overlayColor != null && alpha > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(overlayColor.copy(alpha = alpha)),
            )
        }
    }
}
