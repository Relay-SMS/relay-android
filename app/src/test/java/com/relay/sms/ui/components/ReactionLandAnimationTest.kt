/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-26 asked to try Google-Messages-style reaction motion:
 * the badge arcs in and pops, the bubble pulses, hearts burst, thumbs
 * tilt, laughs shake. These pins keep the flavours mapped to the right
 * emojis and the transforms identity at rest, so a resting badge/bubble
 * is never offset, rotated or scaled.
 */
class ReactionLandAnimationTest {

    @Test
    fun `heart thumbs and laugh get their flavours`() {
        assertThat(reactionLandKind("❤️")).isEqualTo(ReactionLandKind.Heart)
        assertThat(reactionLandKind("💙")).isEqualTo(ReactionLandKind.Heart)
        assertThat(reactionLandKind("👍")).isEqualTo(ReactionLandKind.Thumbs)
        assertThat(reactionLandKind("😂")).isEqualTo(ReactionLandKind.Laugh)
        assertThat(reactionLandKind("😮")).isEqualTo(ReactionLandKind.Plain)
        assertThat(reactionLandKind("🙏")).isEqualTo(ReactionLandKind.Plain)
    }

    @Test
    fun `badge rests exactly at the corner`() {
        assertThat(reactionLandOffsetDp(1f, isOutgoing = true)).isEqualTo(0f to 0f)
        assertThat(reactionLandOffsetDp(1f, isOutgoing = false)).isEqualTo(0f to 0f)
        assertThat(reactionLandScale(1f)).isEqualTo(1f)
        assertThat(reactionLandRotation(1f, ReactionLandKind.Thumbs)).isEqualTo(0f)
        assertThat(reactionLandRotation(1f, ReactionLandKind.Laugh)).isWithin(0.001f).of(0f)
    }

    @Test
    fun `badge starts up and toward the bubble centre`() {
        val (outX, outY) = reactionLandOffsetDp(0f, isOutgoing = true)
        assertThat(outX).isGreaterThan(0f)
        assertThat(outY).isLessThan(0f)
        val (inX, inY) = reactionLandOffsetDp(0f, isOutgoing = false)
        assertThat(inX).isLessThan(0f)
        assertThat(inY).isLessThan(0f)
        assertThat(reactionLandScale(0f)).isLessThan(1f)
    }

    @Test
    fun `arc and pop are big enough to read on device`() {
        // Kristin 2026-12-27: first version was a quick jump/jerk.
        val (outX, outY) = reactionLandOffsetDp(0f, isOutgoing = true)
        assertThat(outX).isAtLeast(40f)
        assertThat(outY).isAtMost(-50f)
        assertThat(reactionLandScale(0f)).isAtMost(0.3f)
        // Explicit pop peak past 1 before settling exactly at 1.
        assertThat(reactionLandScale(0.85f)).isGreaterThan(1.15f)
        assertThat(reactionLandScale(1f)).isEqualTo(1f)
        assertThat(reactionLandRotation(0f, ReactionLandKind.Thumbs)).isAtMost(-24f)
    }

    @Test
    fun `bubble pulse is one gentle swell back to rest`() {
        assertThat(reactionBubblePulseScale(0f)).isEqualTo(1f)
        assertThat(reactionBubblePulseScale(0.5f)).isGreaterThan(1f)
        assertThat(reactionBubblePulseScale(0.5f)).isLessThan(1.05f)
        assertThat(reactionBubblePulseScale(1f)).isWithin(0.001f).of(1f)
    }
}
