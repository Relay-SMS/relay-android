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
 * Kristin 2026-12-26 asked to try Google-Messages-style reaction motion.
 * 2026-12-27 device videos: too fast, and only the heart burst read —
 * thumbs/laugh/plain just arced in. The landing is now two slower beats:
 * arc in, then land with particles bursting out in all directions.
 * These pins keep the flavours mapped to the right emojis, the burst
 * after the landing (not during travel), the ring truly all-direction,
 * and the transforms identity at rest.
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
    fun `landing is slow enough to read and burst waits for it`() {
        // Kristin 2026-12-27: even the strengthened burst was too fast.
        assertThat(REACTION_LAND_DURATION_MS).isAtLeast(900)
        // Badge reaches the corner at the landing, well before the end,
        // and the burst has not started during travel.
        assertThat(reactionLandOffsetDp(LAND_AT, isOutgoing = true)).isEqualTo(0f to 0f)
        assertThat(reactionBurstPhase(LAND_AT)).isEqualTo(0f)
        assertThat(reactionBurstPhase(LAND_AT / 2f)).isEqualTo(0f)
        assertThat(reactionBurstPhase(1f)).isEqualTo(1f)
        // Full size on landing, pop peak during the burst, exact rest.
        assertThat(reactionLandScale(LAND_AT)).isWithin(0.001f).of(1f)
        assertThat(reactionLandScale(0.75f)).isGreaterThan(1.15f)
    }

    @Test
    fun `every flavour bursts in all directions`() {
        // Kristin 2026-12-27: things come out of the landed emoji every
        // way — left, right, up AND down — for thumbs and laugh too,
        // not just hearts.
        ReactionLandKind.entries.forEach { kind ->
            val particles = reactionBurstParticles(kind)
            assertThat(particles.size).isAtLeast(8)
            assertThat(particles.minOf { it.dxDp }).isLessThan(-20f)
            assertThat(particles.maxOf { it.dxDp }).isGreaterThan(20f)
            assertThat(particles.minOf { it.dyDp }).isLessThan(-20f)
            assertThat(particles.maxOf { it.dyDp }).isGreaterThan(20f)
        }
    }

    @Test
    fun `burst glyph copies the flavour`() {
        assertThat(reactionBurstGlyph(ReactionLandState(0.6f, ReactionLandKind.Heart, "💙")))
            .isEqualTo("❤️")
        assertThat(reactionBurstGlyph(ReactionLandState(0.6f, ReactionLandKind.Thumbs, "👍")))
            .isEqualTo("👍")
        assertThat(reactionBurstGlyph(ReactionLandState(0.6f, ReactionLandKind.Thumbs, "👎")))
            .isEqualTo("👎")
        assertThat(reactionBurstGlyph(ReactionLandState(0.6f, ReactionLandKind.Laugh, "😂")))
            .isEqualTo("😂")
        assertThat(reactionBurstGlyph(ReactionLandState(0.6f, ReactionLandKind.Plain, "😮")))
            .isEqualTo("✨")
    }

    @Test
    fun `bubble pulse is one gentle swell back to rest`() {
        assertThat(reactionBubblePulseScale(0f)).isEqualTo(1f)
        assertThat(reactionBubblePulseScale(0.5f)).isGreaterThan(1f)
        assertThat(reactionBubblePulseScale(0.5f)).isLessThan(1.05f)
        assertThat(reactionBubblePulseScale(1f)).isWithin(0.001f).of(1f)
    }
}
