/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.media

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class GifDownscaleTest {

    /** A noisy multi-frame GIF built with the encoder under test's own format. */
    private fun noisyGif(width: Int, height: Int, frames: Int): ByteArray {
        // Build via shrink of a larger synthetic: start from a raw
        // GIF assembled by hand with uncompressed-ish LZW (clear
        // code before every index keeps it valid at any size).
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        fun u16(v: Int) {
            out.write(v and 0xFF)
            out.write(v shr 8 and 0xFF)
        }
        u16(width)
        u16(height)
        out.write(0xF7) // global palette, 256 colours
        out.write(0)
        out.write(0)
        for (i in 0 until 256) {
            out.write(i)
            out.write(255 - i)
            out.write(i * 37 % 256)
        }
        // NETSCAPE loop forever.
        out.write(0x21)
        out.write(0xFF)
        out.write(11)
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(3)
        out.write(1)
        u16(0)
        out.write(0)
        val random = Random(42)
        repeat(frames) { frame ->
            out.write(0x21)
            out.write(0xF9)
            out.write(4)
            out.write(0)
            u16(8)
            out.write(0)
            out.write(0)
            out.write(0x2C)
            u16(0)
            u16(0)
            u16(width)
            u16(height)
            out.write(0)
            out.write(8) // LZW minimum code size
            // Clear (256) before each index: code size stays 9.
            val bits = ByteArrayOutputStream()
            var acc = 0
            var accBits = 0
            fun writeCode(code: Int) {
                acc = acc or (code shl accBits)
                accBits += 9
                while (accBits >= 8) {
                    bits.write(acc and 0xFF)
                    acc = acc ushr 8
                    accBits -= 8
                }
            }
            repeat(width * height) {
                writeCode(256)
                writeCode(random.nextInt(256))
            }
            writeCode(257)
            if (accBits > 0) bits.write(acc and 0xFF)
            val compressed = bits.toByteArray()
            var offset = 0
            while (offset < compressed.size) {
                val chunk = minOf(255, compressed.size - offset)
                out.write(chunk)
                out.write(compressed, offset, chunk)
                offset += chunk
            }
            out.write(0)
            check(frame >= 0)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    @Test
    fun `oversize animated gif shrinks to budget keeping frames and timing`() {
        val gif = noisyGif(320, 200, 12)
        assertThat(gif.size).isGreaterThan(280 * 1024)
        val shrunk = GifDownscale.shrinkToBudget(gif, 280L * 1024)
        assertThat(shrunk).isNotNull()
        assertThat(shrunk!!.size).isAtMost(280 * 1024)
        val info = GifDownscale.info(shrunk)
        assertThat(info).isNotNull()
        assertThat(info!!.frameCount).isAtLeast(2)
        assertThat(info.width).isLessThan(320)
        assertThat(info.loopCount).isEqualTo(0)
        // Timing preserved in total even if frames were thinned.
        assertThat(info.delaysCs.sum()).isEqualTo(12 * 8)
    }

    @Test
    fun `fitting gif returns as-is and non-gif returns null`() {
        val gif = noisyGif(64, 64, 2)
        assertThat(GifDownscale.shrinkToBudget(gif, 10L * 1024 * 1024)).isEqualTo(gif)
        assertThat(GifDownscale.shrinkToBudget(byteArrayOf(1, 2, 3), 2)).isNull()
        assertThat(GifDownscale.info(byteArrayOf(1, 2, 3))).isNull()
    }
}
