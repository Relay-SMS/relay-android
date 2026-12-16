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
 * Round A — the import-time image check, on hand-built headers (no
 * decode, no pixels — the same header-only discipline as the
 * dimension probes): format → size → dimensions → transparency.
 * A non-transparent sticker is rejected here, not discovered in a
 * thread (the desktop blue-background regression).
 */
class StickerImageValidationTest {

    @Test
    fun `a 512x512 RGBA PNG validates`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 6)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `a 512x256 RGBA PNG validates — one side exactly 512`() {
        assertThat(validateStickerImage(pngHeader(512, 256, colourType = 6)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `a grey-plus-alpha PNG validates`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 4)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `a palette PNG with a tRNS chunk validates`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 3, withTrns = true)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `an RGB PNG with no alpha is rejected as not transparent`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 2)))
            .isEqualTo(Result.failure(StickerImageError.NotTransparent))
    }

    @Test
    fun `a palette PNG without a tRNS chunk is rejected as not transparent`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 3, withTrns = false)))
            .isEqualTo(Result.failure(StickerImageError.NotTransparent))
    }

    @Test
    fun `a 100x100 PNG validates — dimensions never reject`() {
        assertThat(validateStickerImage(pngHeader(100, 100, colourType = 6)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `a 1024x1024 PNG validates — dimensions never reject`() {
        assertThat(validateStickerImage(pngHeader(1024, 1024, colourType = 6)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `an over-300KB PNG validates — byte size never rejects`() {
        val bytes = pngHeader(512, 512, colourType = 6) + ByteArray(300 * 1024)
        assertThat(validateStickerImage(bytes))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `a JPEG header with unreadable dimensions is rejected as unreadable`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(40)
        assertThat(validateStickerImage(jpeg))
            .isEqualTo(Result.failure(StickerImageError.Unreadable))
    }

    @Test
    fun `a VP8X WebP with the alpha flag validates`() {
        assertThat(validateStickerImage(webpVp8x(512, 512, alpha = true)))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
    }

    @Test
    fun `a VP8X WebP without the alpha flag is rejected as not transparent`() {
        assertThat(validateStickerImage(webpVp8x(512, 512, alpha = false)))
            .isEqualTo(Result.failure(StickerImageError.NotTransparent))
    }

    @Test
    fun `a VP8L WebP with the alpha bit validates`() {
        assertThat(validateStickerImage(webpVp8l(512, 512, alpha = true)))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
    }

    @Test
    fun `a VP8L WebP without the alpha bit is rejected as not transparent`() {
        assertThat(validateStickerImage(webpVp8l(512, 512, alpha = false)))
            .isEqualTo(Result.failure(StickerImageError.NotTransparent))
    }

    @Test
    fun `a lossy VP8 WebP has no alpha and is rejected`() {
        assertThat(validateStickerImage(webpVp8(512, 512)))
            .isEqualTo(Result.failure(StickerImageError.NotTransparent))
    }

    @Test
    fun `a VP8X WebP at any size validates`() {
        assertThat(validateStickerImage(webpVp8x(256, 256, alpha = true)))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
        assertThat(validateStickerImage(webpVp8x(325, 325, alpha = true)))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
    }

    @Test
    fun `an opaque PNG validates when opaque is allowed — Signal imports only`() {
        assertThat(validateStickerImage(pngHeader(512, 512, colourType = 2), allowOpaque = true))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    @Test
    fun `an animated WebP is detected and an in-spec one validates`() {
        val animated = webpVp8x(512, 512, alpha = true).also { it[20] = 0x12 }
        assertThat(isAnimatedWebP(animated)).isTrue()
        assertThat(isAnimatedSticker(animated)).isTrue()
        assertThat(validateStickerImage(animated)).isEqualTo(Result.success(StickerImageFormat.WEBP))
    }

    @Test
    fun `an animated WebP validates at any size and byte count`() {
        val small = webpVp8x(325, 325, alpha = true).also { it[20] = 0x12 }
        assertThat(validateStickerImage(small))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
        val oversize = webpVp8x(1024, 1024, alpha = true).also { it[20] = 0x12 } +
            ByteArray(600 * 1024)
        assertThat(validateStickerImage(oversize))
            .isEqualTo(Result.success(StickerImageFormat.WEBP))
    }

    @Test
    fun `a still WebP is not animated`() {
        assertThat(isAnimatedWebP(webpVp8x(512, 512, alpha = true))).isFalse()
    }

    /** Minimal PNG: signature + IHDR (+ tRNS when asked), no pixel data. */
    private fun pngHeader(width: Int, height: Int, colourType: Int, withTrns: Boolean = false): ByteArray {
        val out = mutableListOf<Byte>()
        out += byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).toList()
        out += int32Be(13).toList()
        out += "IHDR".toByteArray(Charsets.US_ASCII).toList()
        out += int32Be(width).toList()
        out += int32Be(height).toList()
        out += listOf(8.toByte(), colourType.toByte(), 0, 0, 0)
        out += int32Be(0).toList()
        if (withTrns) {
            out += int32Be(1).toList()
            out += "tRNS".toByteArray(Charsets.US_ASCII).toList()
            out += listOf(0.toByte())
            out += int32Be(0).toList()
        }
        return out.toByteArray()
    }

    /** Minimal VP8X WebP header (30 bytes): flags at 20, dimensions at 24/27. */
    private fun webpVp8x(width: Int, height: Int, alpha: Boolean): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[20] = if (alpha) 0x10 else 0x00
        int24Le(width - 1).copyInto(out, 24)
        int24Le(height - 1).copyInto(out, 27)
        return out
    }

    /** Minimal VP8L WebP header, padded to the 30 probe bytes. */
    private fun webpVp8l(width: Int, height: Int, alpha: Boolean): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8L".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[20] = 0x2F
        val packed = (width - 1) or ((height - 1) shl 14) or ((if (alpha) 1 else 0) shl 28)
        int32Le(packed).copyInto(out, 21)
        return out
    }

    /** Minimal lossy VP8 WebP header (30 bytes): start code at 23, 14-bit dims at 26/28. */
    private fun webpVp8(width: Int, height: Int): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8 ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[23] = 0x9D.toByte()
        out[24] = 0x01
        out[25] = 0x2A
        out[26] = ((width - 1) and 0xFF).toByte()
        out[27] = (((width - 1) ushr 8) and 0x3F).toByte()
        out[28] = ((height - 1) and 0xFF).toByte()
        out[29] = (((height - 1) ushr 8) and 0x3F).toByte()
        return out
    }

    private fun int32Be(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )

    private fun int32Le(value: Int): ByteArray =
        byteArrayOf(
            value.toByte(),
            (value ushr 8).toByte(),
            (value ushr 16).toByte(),
            (value ushr 24).toByte(),
        )

    private fun int24Le(value: Int): ByteArray =
        byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte())
}
