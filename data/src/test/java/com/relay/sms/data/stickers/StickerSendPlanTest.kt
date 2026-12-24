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
 * through the format-agnostic media path, a plain over-cap
 * sticker downscales automatically, and an encrypted over-cap
 * sticker shrinks to fit one MMS instead of chunking — never
 * JPEG-compressed.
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
    fun `an over-cap sticker downscales plain instead of refusing`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = false, 300_000, "0.webp"))
            .isEqualTo(StickerSendPlan.DownscaleAsPng("sticker-0.png"))
        assertThat(decideStickerSend(StickerImageFormat.PNG, encrypted = false, 900_000, "0.png"))
            .isEqualTo(StickerSendPlan.DownscaleAsPng("sticker-0.png"))
        assertThat(decideStickerSend(StickerImageFormat.TGS, encrypted = false, 900_000, "0.tgs"))
            .isEqualTo(StickerSendPlan.DownscaleAsPng("sticker-0.png"))
    }

    @Test
    fun `an over-cap sticker shrinks E2E to fit one MMS instead of chunking`() {
        assertThat(decideStickerSend(StickerImageFormat.WEBP, encrypted = true, 300_000, "0.webp"))
            .isEqualTo(StickerSendPlan.ShrinkEncrypted("sticker-0.webp"))
        assertThat(decideStickerSend(StickerImageFormat.PNG, encrypted = true, 300_000, "0.png"))
            .isEqualTo(StickerSendPlan.ShrinkEncrypted("sticker-0.png"))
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

    @Test
    fun `downscale target sits safely under the carrier cap`() {
        assertThat(STICKER_MMS_TARGET_BYTES).isEqualTo(256L * 1024L)
        assertThat(STICKER_MMS_TARGET_BYTES)
            .isLessThan(com.relay.sms.core.mms.MmsConstants.CARRIER_PAYLOAD_CAP_BYTES)
    }

    @Test
    fun `downscale ladder predicts from byte ratio then descends`() {
        assertThat(stickerMmsDownscaleSides(512, 512, 300_000))
            .containsExactly(448, 384, 320, 256, 192, 128, 96, 64).inOrder()
        val huge = stickerMmsDownscaleSides(512, 512, 2_000_000)
        assertThat(huge.first()).isEqualTo(128)
        assertThat(huge.last()).isEqualTo(64)
        assertThat(huge).isEqualTo(huge.sortedDescending())
    }

    @Test
    fun `scaled dimensions preserve aspect and alpha-safe minimums`() {
        assertThat(stickerScaledDimensions(512, 256, 320)).isEqualTo(320 to 160)
        assertThat(stickerScaledDimensions(512, 8, 64)).isEqualTo(64 to 1)
        assertThat(stickerScaledDimensions(256, 512, 512)).isEqualTo(256 to 512)
        assertThat(stickerScaledDimensions(0, 512, 320)).isNull()
    }
}
