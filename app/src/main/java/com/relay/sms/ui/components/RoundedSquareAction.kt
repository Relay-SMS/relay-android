/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The Details action-row geometry, measured from Kristin's
 * Details.png (390dp wide): 60dp rounded squares, 20dp gaps
 * (45dp side margins), 24dp icons, 13sp labels about 10dp under
 * the squares. The sticker view-pack actions render through the
 * same component so the two screens cannot drift apart.
 */
internal object RoundedSquareAction {
    val buttonSize: Dp = 60.dp
    val cornerRadius: Dp = 20.dp
    val iconSize: Dp = 24.dp
    val rowGap: Dp = 20.dp
    val labelGap: Dp = 10.dp
    val labelFontSize = 13.sp
}

/**
 * The grouped-list grey the Details squares sit on: one step
 * lighter in dark mode, exactly [RelayGroupItem]'s rule.
 */
@Composable
fun relayGroupColor(): Color {
    val cs = MaterialTheme.colorScheme
    val surfaceLuma = 0.2126f * cs.surface.red + 0.7152f * cs.surface.green + 0.0722f * cs.surface.blue
    return if (surfaceLuma < 0.5f) cs.surfaceContainerHigh else cs.surfaceContainer
}

/** One rounded-square action: icon in the square, label under it. */
@Composable
fun RoundedSquareActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    iconSize: Dp = RoundedSquareAction.iconSize,
) {
    Column(
        modifier = modifier.widthIn(min = RoundedSquareAction.buttonSize),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            onClick = onClick,
            modifier = Modifier.size(RoundedSquareAction.buttonSize),
            shape = RoundedCornerShape(RoundedSquareAction.cornerRadius),
            color = relayGroupColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                when {
                    icon != null -> Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(iconSize),
                    )
                    iconPainter != null -> Icon(
                        painter = iconPainter,
                        contentDescription = null,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(RoundedSquareAction.labelGap))
        Text(
            text = label,
            fontSize = RoundedSquareAction.labelFontSize,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * A centered row of [RoundedSquareActionButton]s. The gap is the
 * measured 20dp wherever it fits; in the 315dp tablet Details
 * panel four squares leave only 75dp for three gaps, so the gap
 * shrinks (never the squares) instead of clipping.
 */
@Composable
fun RoundedSquareActionRow(
    actionCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val gap = if (actionCount <= 1) {
            0.dp
        } else {
            val fit = (maxWidth - RoundedSquareAction.buttonSize * actionCount) / (actionCount - 1)
            minOf(RoundedSquareAction.rowGap, fit).coerceAtLeast(4.dp)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.Top,
        ) {
            content()
        }
    }
}
