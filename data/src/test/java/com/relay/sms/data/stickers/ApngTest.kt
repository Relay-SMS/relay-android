/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.imageio.ImageIO

/**
 * The own-code APNG parser: frames rebuilt as standalone PNGs with
 * their placement, delay, dispose and blend operations, for both
 * APNG shapes (default image is frame 0, or a still poster).
 */
class ApngTest {

    @Test
    fun `default image as frame zero plus an fdAT frame`() {
        val apng = apngBytes(defaultIsFirstFrame = true)
        assertThat(isApng(apng)).isTrue()
        val animation = parseApng(apng)!!
        assertThat(animation.width).isEqualTo(512)
        assertThat(animation.height).isEqualTo(512)
        assertThat(animation.loopCount).isEqualTo(0)
        assertThat(animation.frames).hasSize(2)
        val first = animation.frames[0]
        assertThat(first.x).isEqualTo(0)
        assertThat(first.y).isEqualTo(0)
        assertThat(first.delayMs).isEqualTo(100)
        assertThat(first.disposeOp).isEqualTo(ApngDisposeOp.NONE)
        assertThat(first.blendOp).isEqualTo(ApngBlendOp.SOURCE)
        val second = animation.frames[1]
        assertThat(second.x).isEqualTo(10)
        assertThat(second.y).isEqualTo(20)
        assertThat(second.width).isEqualTo(256)
        assertThat(second.delayMs).isEqualTo(50)
        assertThat(second.disposeOp).isEqualTo(ApngDisposeOp.BACKGROUND)
        assertThat(second.blendOp).isEqualTo(ApngBlendOp.OVER)
        // Each rebuilt frame is a PNG carrying its own IHDR size.
        assertThat(pngChunks(second.pngBytes).first().first).isEqualTo("IHDR")
        assertThat(readInt32Be(pngChunks(second.pngBytes).first().second, 0)).isEqualTo(256)
        assertThat(pngChunks(second.pngBytes).map { it.first }).containsExactly("IHDR", "IDAT", "IEND").inOrder()
    }

    @Test
    fun `real APNG bytes parse and every rebuilt frame decodes to its pixels`() {
        // Diagnostic-grade (Kristin 2026-12-03: stickers still
        // not animated after the loop fix): real zlib IDAT/fdAT
        // payloads, not placeholder bytes — parse, rebuild, then
        // decode each frame PNG with a real PNG decoder and
        // check the pixels actually change frame to frame.
        val apng = realApngBytes()
        assertThat(isApng(apng)).isTrue()
        assertThat(isAnimatedSticker(apng)).isTrue()
        val animation = parseApng(apng)!!
        assertThat(animation.loopCount).isEqualTo(0)
        assertThat(animation.frames).hasSize(3)
        val pixels = animation.frames.map { frame ->
            val image = ImageIO.read(frame.pngBytes.inputStream())
            assertThat(image).isNotNull()
            assertThat(image.width).isEqualTo(4)
            assertThat(image.height).isEqualTo(4)
            image.getRGB(0, 0)
        }
        assertThat(pixels.toSet()).hasSize(3)
        assertThat(animation.frames.map { it.delayMs })
            .containsExactly(100L, 100L, 100L).inOrder()
    }

    /** A real 3-frame 4x4 APNG: red, green, blue full frames. */
    private fun realApngBytes(): ByteArray {
        val out = mutableListOf<Byte>()
        out += pngSignature().toList()
        out += chunk("IHDR", ihdr(4, 4)).toList()
        out += chunk("acTL", int32Be(3) + int32Be(0)).toList()
        var sequence = 0
        val colors = listOf(
            byteArrayOf(255.toByte(), 0, 0, 255.toByte()),
            byteArrayOf(0, 255.toByte(), 0, 255.toByte()),
            byteArrayOf(0, 0, 255.toByte(), 255.toByte()),
        )
        colors.forEachIndexed { index, rgba ->
            out += chunk("fcTL", fctl(sequence++, 4, 4, 0, 0, 1, 10, 0, 0)).toList()
            val idat = zlibScanlines(rgba)
            if (index == 0) {
                out += chunk("IDAT", idat).toList()
            } else {
                out += chunk("fdAT", int32Be(sequence++) + idat).toList()
            }
        }
        out += chunk("IEND", ByteArray(0)).toList()
        return out.toByteArray()
    }

    /** Zlib-compressed RGBA scanlines (filter 0) of a solid 4x4. */
    private fun zlibScanlines(rgba: ByteArray): ByteArray {
        val raw = ByteArray(4 * (1 + 4 * 4))
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                rgba.copyInto(raw, row * 17 + 1 + col * 4)
            }
        }
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val buffer = ByteArray(256)
        val length = deflater.deflate(buffer)
        deflater.end()
        return buffer.copyOf(length)
    }

    @Test
    fun `loop count zero loops forever and never finishes`() {
        // Signal animated stickers carry num_plays 0 (loop
        // seamlessly); playback counting down from it froze them
        // on frame 0.
        assertThat(apngLoopFinished(loopCount = 0, loopsCompleted = 0)).isFalse()
        assertThat(apngLoopFinished(loopCount = 0, loopsCompleted = 100)).isFalse()
        assertThat(apngLoopFinished(loopCount = 2, loopsCompleted = 1)).isFalse()
        assertThat(apngLoopFinished(loopCount = 2, loopsCompleted = 2)).isTrue()
    }

    @Test
    fun `a still poster default image takes no part in the animation`() {
        val animation = parseApng(apngBytes(defaultIsFirstFrame = false))!!
        assertThat(animation.frames).hasSize(1)
        assertThat(animation.frames.single().width).isEqualTo(256)
    }

    @Test
    fun `a still PNG is not an APNG`() {
        val still = pngSignature() + chunk("IHDR", ihdr(512, 512)) +
            chunk("IDAT", byteArrayOf(1, 2, 3)) + chunk("IEND", ByteArray(0))
        assertThat(isApng(still)).isFalse()
        assertThat(parseApng(still)).isNull()
    }

    @Test
    fun `an APNG validates at any canvas size`() {
        assertThat(validateStickerImage(apngBytes(defaultIsFirstFrame = true)))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
        val small = apngBytes(defaultIsFirstFrame = true, canvas = 325)
        assertThat(validateStickerImage(small))
            .isEqualTo(Result.success(StickerImageFormat.PNG))
    }

    /** A two-frame APNG: acTL, optional fcTL+IDAT, then fcTL+fdAT. */
    private fun apngBytes(defaultIsFirstFrame: Boolean, canvas: Int = 512): ByteArray {
        val out = mutableListOf<Byte>()
        out += pngSignature().toList()
        out += chunk("IHDR", ihdr(canvas, canvas)).toList()
        out += chunk("acTL", int32Be(2) + int32Be(0)).toList()
        var sequence = 0
        if (defaultIsFirstFrame) {
            out += chunk("fcTL", fctl(sequence++, canvas, canvas, 0, 0, 1, 10, 0, 0)).toList()
        }
        out += chunk("IDAT", byteArrayOf(9, 9, 9)).toList()
        out += chunk("fcTL", fctl(sequence++, 256, 256, 10, 20, 1, 20, 1, 1)).toList()
        out += chunk("fdAT", int32Be(sequence) + byteArrayOf(7, 7)).toList()
        out += chunk("IEND", ByteArray(0)).toList()
        return out.toByteArray()
    }

    private fun fctl(
        sequence: Int,
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        delayNum: Int,
        delayDen: Int,
        dispose: Int,
        blend: Int,
    ): ByteArray {
        val out = ByteArray(26)
        int32Be(sequence).copyInto(out, 0)
        int32Be(width).copyInto(out, 4)
        int32Be(height).copyInto(out, 8)
        int32Be(x).copyInto(out, 12)
        int32Be(y).copyInto(out, 16)
        out[20] = (delayNum ushr 8).toByte()
        out[21] = delayNum.toByte()
        out[22] = (delayDen ushr 8).toByte()
        out[23] = delayDen.toByte()
        out[24] = dispose.toByte()
        out[25] = blend.toByte()
        return out
    }

    private fun ihdr(width: Int, height: Int): ByteArray =
        int32Be(width) + int32Be(height) + byteArrayOf(8, 6, 0, 0, 0)

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        return int32Be(data.size) + typeBytes + data + int32Be(crc.value.toInt())
    }

    private fun pngSignature(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun int32Be(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )
}
