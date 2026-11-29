/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.ui.theme.bubbleIncomingColor

/**
 * Round 62 — typing indicators: the animated 3-dots bubble, as
 * Kristin described it — "just the 3 dots slightly moving up/down
 * and slightly flashing", inside a bubble. Shown at the bottom of
 * the thread while the peer types (1:1 only) — round 67 moved it
 * into the list (the first item, below the newest message) so it
 * scrolls away with the messages instead of staying pinned above
 * the composer — and its dots-only sibling ([TypingIndicatorDots])
 * replaces the preview line in the conversation list.
 *
 * Round 65 — a little taller: the vertical padding is 14dp
 * (was 12dp), +2dp top and bottom, so the bubble reads less
 * cramped on device.
 *
 * Round 67 — taller again: the vertical padding is 17dp
 * (+3dp top and bottom), as Kristin asked — the bubble keeps
 * growing with the thread's breathing room.
 *
 * One shared infinite transition per dot, phase-shifted by the
 * dot's index so the dots rise and fall in sequence: a 900 ms
 * cycle (rise 300 ms, fall 300 ms, rest 300 ms) with the alpha
 * dipping to 0.45 at the top of the rise — the "slightly
 * flashing". The animation is purely local: it starts when the
 * composable enters and stops when it leaves, so it never runs
 * while nobody is typing.
 */
@Composable
fun TypingIndicatorBubble(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .background(bubbleIncomingColor(cs), RoundedCornerShape(18.dp))
            .padding(horizontal = 16.dp, vertical = 17.dp),
        contentAlignment = Alignment.Center,
    ) {
        TypingIndicatorDots(dotSize = 8.dp)
    }
}

/**
 * Round 62 — the 3 animated dots without the bubble chrome:
 * the conversation-list preview replacement (the whole preview
 * line goes away and just these dots show there). Same
 * animation as the bubble, smaller dots.
 */
@Composable
fun TypingIndicatorDots(
    modifier: Modifier = Modifier,
    dotSize: Dp = 6.dp,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { index ->
            TypingDot(index = index, dotSize = dotSize)
        }
    }
}

@Composable
private fun TypingDot(index: Int, dotSize: Dp) {
    val transition = rememberInfiniteTransition(label = "typing-dot-$index")
    val offsetY by transition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 900
                0f at 0
                -4f at 300
                0f at 600
            },
            repeatMode = RepeatMode.Restart,
            initialStartOffset = StartOffset(index * 150),
        ),
        label = "typing-dot-offset-$index",
    )
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 900
                1f at 0
                0.45f at 300
                1f at 600
            },
            repeatMode = RepeatMode.Restart,
            initialStartOffset = StartOffset(index * 150),
        ),
        label = "typing-dot-alpha-$index",
    )
    Box(
        modifier = Modifier
            .size(dotSize)
            .offset(y = offsetY.dp)
            .background(
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                shape = CircleShape,
            ),
    )
}
