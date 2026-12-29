/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.data.media

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-28 — Maria's two bunny greeting cards in a
 * plain SMS group did not stack: downscaled inside the 512px
 * sticker canvas, the shape-only rule read opaque photos as
 * stickers. The header transparency probe is the deciding
 * signal: opaque (no alpha, no animation) is a photo, an
 * alpha channel / tRNS / animation is sticker-shaped until a
 * pixel scan says otherwise.
 */
class ImageTransparencyTest {

    @Test
    fun `an opaque RGB greeting-card PNG is opaque`() {
        val png = pngFile(426, 512, colourType = 2)
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.OPAQUE)
    }

    @Test
    fun `an RGBA PNG declares alpha`() {
        val png = pngFile(512, 512, colourType = 6)
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.ALPHA)
    }

    @Test
    fun `a palette PNG with a transparent tRNS entry declares alpha`() {
        val png = pngFile(
            72,
            72,
            colourType = 3,
            extra = listOf(
                chunk("PLTE", byteArrayOf(0xFF.toByte(), 0xD9.toByte(), 0)),
                chunk("tRNS", byteArrayOf(0, 0xFF.toByte())),
            ),
        )
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.ALPHA)
    }

    @Test
    fun `a palette PNG with all-opaque tRNS is opaque`() {
        val png = pngFile(
            72,
            72,
            colourType = 3,
            extra = listOf(
                chunk("PLTE", byteArrayOf(0xFF.toByte(), 0xD9.toByte(), 0)),
                chunk("tRNS", byteArrayOf(0xFF.toByte(), 0xFF.toByte())),
            ),
        )
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.OPAQUE)
    }

    @Test
    fun `an RGB PNG with a tRNS chunk declares alpha`() {
        val png = pngFile(
            256,
            256,
            colourType = 2,
            extra = listOf(chunk("tRNS", ByteArray(6))),
        )
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.ALPHA)
    }

    @Test
    fun `an APNG is animated whatever its colour type`() {
        val png = pngFile(
            512,
            512,
            colourType = 6,
            extra = listOf(chunk("acTL", ByteArray(8))),
        )
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.ANIMATED)
    }

    @Test
    fun `a truncated PNG prefix is unknown, not opaque`() {
        // Signature + IHDR only: a tRNS/acTL could still follow.
        val png = pngFile(426, 512, colourType = 2).copyOf(33)
        assertThat(probePngTransparency(png)).isEqualTo(ImageTransparency.UNKNOWN)
        assertThat(probePngTransparency(ByteArray(10)))
            .isEqualTo(ImageTransparency.UNKNOWN)
    }

    @Test
    fun `a crafted huge PNG chunk length is unknown, not a crash`() {
        // Length near Int.MAX_VALUE: the bounds sum must not
        // overflow negative and walk the offset backwards.
        val png = pngFile(
            72,
            72,
            colourType = 2,
            extra = listOf(chunk("gAMA", ByteArray(0))),
        )
        png.intInto(33, 0x7FFFFFF0)
        assertThat(probePngTransparency(png))
            .isEqualTo(ImageTransparency.UNKNOWN)
        val palette = pngFile(
            72,
            72,
            colourType = 3,
            extra = listOf(chunk("tRNS", ByteArray(0))),
        )
        palette.intInto(33, 0x7FFFFFF0)
        assertThat(probePngTransparency(palette))
            .isEqualTo(ImageTransparency.UNKNOWN)
    }

    @Test
    fun `a lossy WebP photo is opaque`() {
        assertThat(probeWebpTransparency(webpHeader("VP8 ")))
            .isEqualTo(ImageTransparency.OPAQUE)
    }

    @Test
    fun `a lossless WebP alpha bit declares alpha`() {
        val alpha = webpHeader("VP8L").apply {
            // Packed word at 21: alpha-used is bit 28.
            this[24] = 0x10
        }
        assertThat(probeWebpTransparency(alpha)).isEqualTo(ImageTransparency.ALPHA)
        assertThat(probeWebpTransparency(webpHeader("VP8L")))
            .isEqualTo(ImageTransparency.OPAQUE)
    }

    @Test
    fun `an extended WebP flags alpha and animation`() {
        val alpha = webpHeader("VP8X").apply { this[20] = 0x10 }
        val animated = webpHeader("VP8X").apply { this[20] = 0x12 }
        assertThat(probeWebpTransparency(alpha)).isEqualTo(ImageTransparency.ALPHA)
        assertThat(probeWebpTransparency(animated))
            .isEqualTo(ImageTransparency.ANIMATED)
        assertThat(probeWebpTransparency(webpHeader("VP8X")))
            .isEqualTo(ImageTransparency.OPAQUE)
    }

    @Test
    fun `non-WebP bytes are unknown`() {
        assertThat(probeWebpTransparency(ByteArray(30)))
            .isEqualTo(ImageTransparency.UNKNOWN)
    }

    /** Signature + IHDR + [extra] chunks + IDAT + IEND. */
    private fun pngFile(
        width: Int,
        height: Int,
        colourType: Int,
        extra: List<ByteArray> = emptyList(),
    ): ByteArray {
        val ihdr = ByteArray(13)
        ihdr.intInto(0, width)
        ihdr.intInto(4, height)
        ihdr[8] = 8
        ihdr[9] = colourType.toByte()
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return signature + chunk("IHDR", ihdr) +
            extra.fold(ByteArray(0)) { acc, part -> acc + part } +
            chunk("IDAT", ByteArray(0)) + chunk("IEND", ByteArray(0))
    }

    /** One PNG chunk: length + type + data + CRC (zero — never checked). */
    private fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArray(12 + data.size)
        out.intInto(0, data.size)
        type.toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        data.copyInto(out, 8)
        return out
    }

    /** RIFF/WEBP header carrying one chunk type; flags/packed bytes zero. */
    private fun webpHeader(chunkType: String): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        chunkType.toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        return out
    }

    private fun ByteArray.intInto(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }
}
