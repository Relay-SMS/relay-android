/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round A — the single-sticker send decision: plain MMS converts
 * WebP → PNG (carriers expect PNG), E2E sends the original WebP
 * through the format-agnostic media path, and an over-cap sticker
 * is refused in both modes — never JPEG-compressed.
 */
class StickerSendPlanTest {

    @Test
    fun `a plain WebP sticker sends as PNG`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = false, 100_000, "0.webp"))
            .isEqualTo(StickerSendPlan.SendAsPng("sticker-0.png"))
    }

    @Test
    fun `a plain PNG sticker sends as PNG`() {
        assertThat(decideStickerSend(StickerImageFormat.PNG, encrypted = false, 100_000, "0.png"))
            .isEqualTo(StickerSendPlan.SendAsPng("sticker-0.png"))
    }

    @Test
    fun `an E2E WebP sticker sends as the original WebP`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = true, 100_000, "0.webp"))
            .isEqualTo(StickerSendPlan.SendOriginal("sticker-0.webp", "image/webp"))
    }

    @Test
    fun `an E2E PNG sticker sends as the original PNG`() {
        assertThat(decideStickerSend(StickerImageFormat.PNG, encrypted = true, 100_000, "0.png"))
            .isEqualTo(StickerSendPlan.SendOriginal("sticker-0.png", "image/png"))
    }

    @Test
    fun `a plain tgs sticker sends its first frame as PNG`() {
        assertThat(decideStickerSend(StickerImageFormat.TGS, encrypted = false, 50_000, "0.tgs"))
            .isEqualTo(StickerSendPlan.SendAsPng("sticker-0.png"))
    }

    @Test
    fun `an E2E tgs sticker sends the original`() {
        assertThat(decideStickerSend(StickerImageFormat.TGS, encrypted = true, 50_000, "0.tgs"))
            .isEqualTo(StickerSendPlan.SendOriginal("sticker-0.tgs", "application/x-tgsticker"))
    }

    @Test
    fun `an over-cap sticker is refused plain`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = false, 300_000, "0.webp"))
            .isEqualTo(StickerSendPlan.RefusedTooLarge)
    }

    @Test
    fun `an over-cap sticker is refused E2E too`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = true, 300_000, "0.webp"))
            .isEqualTo(StickerSendPlan.RefusedTooLarge)
    }

    @Test
    fun `a sticker at exactly the cap is allowed`() {
        assertThat(
            decideStickerSend(
                StickerImageFormat.PNG,
                encrypted = false,
                280L * 1024L,
                "0.png",
            ),
        ).isEqualTo(StickerSendPlan.SendAsPng("sticker-0.png"))
    }

    @Test
    fun `the sticker prefix is added once and never doubled`() {
        assertThat(stickerSendFileName("0.webp")).isEqualTo("sticker-0.webp")
        assertThat(stickerSendFileName("sticker-0.webp")).isEqualTo("sticker-0.webp")
        assertThat(stickerSendFileName("0.webp", forcePng = true)).isEqualTo("sticker-0.png")
    }
}
