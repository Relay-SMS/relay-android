/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Tap-to-jump highlight — the desktop mirror (round 74, Kristin
 * 2026-12-01): on desktop, tapping a reply quote jumps to the original
 * message and rings the bubble with a brand border that fades in and
 * disappears (`bubble-flash` in `theme.css`: a 3px brand ring, 1.2s).
 * Mobile used to tint the whole row instead (round 72: a primary
 * 12% wash over the item, including the day separator). The ring
 * belongs on the bubble itself, so the landing spot is drawn by each
 * bubble body ([jumpHighlightRing]) and the item only carries the
 * 0/1 target down through [LocalJumpHighlightAlpha] — the bubble
 * components sit at (or near) the Detekt 20-parameter limit, so the
 * flag rides a CompositionLocal instead of a new parameter on each
 * of them, and each bubble body animates its own ring alpha. The
 * 300ms tween fades the ring in on landing and back out when the
 * screen clears the highlight (1500ms, the desktop timer); the
 * decrypt-failed placeholder row has no bubble to ring, so it stays
 * unhighlighted.
 */
internal val LocalJumpHighlightAlpha = staticCompositionLocalOf { 0f }

/**
 * Whether [targetId] names this thread item — the message itself, or
 * the leader of the chunked transfer it renders (the ring and the
 * pinned flag ride the leader). A null target matches NOTHING: the
 * leader id is null on every ordinary message, so comparing the two
 * nullable ids directly made `null == null` true and ringed every
 * bubble in the thread whenever no jump was in flight (Kristin
 * 2026-12-06, blue outline on all incoming group texts).
 */
internal fun messageOrLeaderMatchesTarget(
    messageId: Long,
    leaderMessageId: Long?,
    targetId: Long?,
): Boolean = targetId != null && (messageId == targetId || leaderMessageId == targetId)

/**
 * The jump ring for one bubble body: a 3px border in the brand
 * (primary) colour at the item's animated alpha, following the
 * bubble's own [shape]. Transparent while the alpha is 0, so
 * non-landing bubbles pay no drawing cost for it. A plain
 * function (not a `Modifier` extension) so call sites read as
 * `.then(jumpHighlightRing(shape))` in the modifier chain.
 */
@Composable
fun jumpHighlightRing(shape: Shape): Modifier {
    val alpha by animateFloatAsState(
        targetValue = LocalJumpHighlightAlpha.current,
        animationSpec = tween(durationMillis = 300),
        label = "jumpHighlightRing",
    )
    if (alpha <= 0f) return Modifier
    return Modifier.border(
        width = 3.dp,
        color = MaterialTheme.colorScheme.primary.copy(alpha = alpha),
        shape = shape,
    )
}
