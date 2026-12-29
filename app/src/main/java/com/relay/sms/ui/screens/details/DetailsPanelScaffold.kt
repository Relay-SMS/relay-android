/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.components.GlassBarBackground
import com.relay.sms.ui.components.GlassBarEdge
import com.relay.sms.ui.theme.RelayText

/**
 * The panel frame shared by conversation and note Details: the
 * scrolling rows fill the panel and pass UNDER the fixed header,
 * whose background is the thread header's treatment exactly —
 * [GlassBarBackground]'s gradient feather (Kristin, 2026-12-29:
 * no solid black header bar), following the same Appearance
 * transparent-bars switch: off paints the solid bar with no
 * feather, exactly like the thread header. Plain overlay [Box]es,
 * no Scaffold/Surface over the list, so the feather strip never
 * blocks touches to the rows scrolling beneath it; the back
 * button and title sit above the gradient, fully opaque.
 *
 * Round 42 — the surface extends full-height behind the
 * transparent system bars; the list's content padding (status
 * inset + the 64dp header, navigation inset at the bottom)
 * keeps the first/last rows clear of them at rest, so the
 * resting layout is unchanged.
 */
@Composable
internal fun DetailsPanelScaffold(
    isWide: Boolean,
    onClose: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val statusTop = with(density) {
        WindowInsets.statusBars.getTop(density).toDp()
    }
    val navBottom = with(density) {
        WindowInsets.navigationBars.getBottom(density).toDp()
    }
    Box(
        modifier = Modifier
            .background(cs.surface)
            .then(
                if (isWide) Modifier.width(DETAILS_PANEL_WIDTH_DP.dp) else Modifier.fillMaxWidth(),
            )
            .fillMaxHeight(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = statusTop + DETAILS_HEADER_HEIGHT_DP.dp,
                bottom = navBottom,
            ),
            content = content,
        )
        // Header — back arrow + title, fixed while the rest
        // scrolls under its feather.
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth(),
        ) {
            GlassBarBackground(
                edge = GlassBarEdge.TOP,
                modifier = Modifier.matchParentSize(),
            )
            Row(
                modifier = Modifier
                    .statusBarsPadding()
                    .fillMaxWidth()
                    .height(DETAILS_HEADER_HEIGHT_DP.dp)
                    .padding(start = 4.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClose)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.details_panel_title),
                    style = RelayText.ThreadTitle,
                    color = cs.onSurface,
                )
            }
        }
    }
}

/** The Details header's height — the thread header's 64dp. */
private const val DETAILS_HEADER_HEIGHT_DP: Int = 64

/** The wide (tablet) panel width — the desktop pane's 315dp. */
private const val DETAILS_PANEL_WIDTH_DP: Int = 315
