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
 * Kristin 2026-12-28 — opening a thread plays a keyword effect for a
 * matching message that was not read yet, and never replays it: not
 * for an already-read match, not once the played-through watermark
 * covers it, and not after a suppressed opening.
 */
class MessageEffectsOpeningTest {

    private fun incoming(id: Long, body: String, read: Boolean) =
        MessageEffectCandidate(id = id, body = body, incoming = true, read = read)

    private fun outgoing(id: Long, body: String) =
        MessageEffectCandidate(id = id, body = body, incoming = false, read = true)

    private fun opening(
        candidates: List<MessageEffectCandidate>,
        playedThrough: Map<MessageEffectKind, Long> = emptyMap(),
        enabled: Boolean = true,
        reduceMotion: Boolean = false,
    ): Set<MessageEffectKind> = openingMessageEffects(
        candidates = candidates,
        playedThrough = playedThrough,
        enabled = enabled,
        reduceMotion = reduceMotion,
    )

    @Test
    fun `unread matching incoming plays on opening`() {
        assertThat(opening(listOf(incoming(7L, "Happy Birthday!", read = false))))
            .containsExactly(MessageEffectKind.BIRTHDAY)
    }

    @Test
    fun `unread match that is not the latest message still plays`() {
        val candidates = listOf(
            incoming(7L, "Happy Birthday!", read = false),
            incoming(8L, "see you at six", read = false),
        )
        assertThat(opening(candidates)).containsExactly(MessageEffectKind.BIRTHDAY)
    }

    @Test
    fun `already-read match does not play on opening`() {
        assertThat(opening(listOf(incoming(7L, "Happy Birthday!", read = true))))
            .isEmpty()
    }

    @Test
    fun `outgoing match does not play on opening`() {
        assertThat(opening(listOf(outgoing(7L, "Happy Birthday!")))).isEmpty()
    }

    @Test
    fun `multiple unread matches for one effect play it once`() {
        val candidates = listOf(
            incoming(7L, "Happy Birthday!", read = false),
            incoming(8L, "hbd!!", read = false),
            incoming(9L, "birthday again", read = false),
        )
        assertThat(opening(candidates)).containsExactly(MessageEffectKind.BIRTHDAY)
        assertThat(openingMessageEffectWatermarks(candidates))
            .containsExactly(MessageEffectKind.BIRTHDAY, 9L)
    }

    @Test
    fun `unread matches for distinct effects each play once`() {
        val candidates = listOf(
            incoming(7L, "Happy Birthday!", read = false),
            incoming(8L, "congrats, boom!", read = false),
        )
        assertThat(opening(candidates)).containsExactly(
            MessageEffectKind.BIRTHDAY,
            MessageEffectKind.FIREWORKS,
        )
    }

    @Test
    fun `watermark covering the unread match prevents a replay`() {
        // Played live (or on an earlier opening) but the process died
        // before mark-read landed, so the message is still unread.
        val candidates = listOf(incoming(7L, "Happy Birthday!", read = false))
        assertThat(
            opening(
                candidates,
                playedThrough = mapOf(MessageEffectKind.BIRTHDAY to 7L),
            ),
        ).isEmpty()
    }

    @Test
    fun `newer unread match past the watermark still plays`() {
        val candidates = listOf(
            incoming(7L, "Happy Birthday!", read = true),
            incoming(9L, "Happy Birthday!", read = false),
        )
        assertThat(
            opening(
                candidates,
                playedThrough = mapOf(MessageEffectKind.BIRTHDAY to 7L),
            ),
        ).containsExactly(MessageEffectKind.BIRTHDAY)
    }

    @Test
    fun `toggle off suppresses the opening play but still records`() {
        val candidates = listOf(incoming(7L, "Happy Birthday!", read = false))
        assertThat(opening(candidates, enabled = false)).isEmpty()
        // The host records this watermark either way, so turning the
        // toggle back on cannot replay the suppressed opening.
        assertThat(openingMessageEffectWatermarks(candidates))
            .containsExactly(MessageEffectKind.BIRTHDAY, 7L)
    }

    @Test
    fun `reduce motion suppresses the opening play`() {
        val candidates = listOf(incoming(7L, "Happy Birthday!", read = false))
        assertThat(opening(candidates, reduceMotion = true)).isEmpty()
    }

    @Test
    fun `live play matches either direction and honors suppression`() {
        assertThat(liveMessageEffects("Happy Birthday!", enabled = true, reduceMotion = false))
            .containsExactly(MessageEffectKind.BIRTHDAY)
        assertThat(liveMessageEffects("Happy Birthday!", enabled = false, reduceMotion = false))
            .isEmpty()
        assertThat(liveMessageEffects("Happy Birthday!", enabled = true, reduceMotion = true))
            .isEmpty()
        assertThat(liveMessageEffects("see you at six", enabled = true, reduceMotion = false))
            .isEmpty()
    }

    @Test
    fun `unread christmas plays once on opening and watermark prevents replay`() {
        val candidates = listOf(incoming(7L, "Merry Christmas!", read = false))
        assertThat(opening(candidates)).containsExactly(MessageEffectKind.CHRISTMAS)
        assertThat(openingMessageEffectWatermarks(candidates))
            .containsExactly(MessageEffectKind.CHRISTMAS, 7L)
        assertThat(
            opening(
                candidates,
                playedThrough = mapOf(MessageEffectKind.CHRISTMAS to 7L),
            ),
        ).isEmpty()
        assertThat(opening(candidates, enabled = false)).isEmpty()
        assertThat(liveMessageEffects("happy fall", enabled = true, reduceMotion = false))
            .containsExactly(MessageEffectKind.THANKSGIVING)
    }
}
