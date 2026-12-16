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
 * The animated WebP muxer, exercised with synthetic static WebP
 * files (hand-built RIFF containers around dummy frame chunks):
 * the container shape, frame headers and refusals are pure byte
 * work, so they are provable on plain JVM. Whether Android's
 * encoder output muxes into a file every decoder animates is
 * device proof.
 */
class AnimatedWebpMuxerTest {

    @Test
    fun `lossless frames mux into an animated webp`() {
        val frame = WebpMuxFrame(
            staticWebpBytes = staticWebp("VP8L", byteArrayOf(1, 2, 3, 4, 5)),
            x = 0,
            y = 0,
            width = 512,
            height = 512,
            delayMs = 100,
            disposeToBackground = true,
            blendOver = false,
        )
        val muxed = muxAnimatedWebp(512, 512, loopCount = 0, frames = listOf(frame, frame))
        assertThat(muxed).isNotNull()
        assertThat(isAnimatedWebP(muxed!!)).isTrue()
        assertThat(webpChunks(muxed)).containsExactly("VP8X", "ANIM", "ANMF", "ANMF").inOrder()
        // RIFF size covers everything after the size field itself.
        assertThat(readInt32Le(muxed, 4)).isEqualTo(muxed.size - 8)
    }

    @Test
    fun `anmf header carries geometry duration and flags`() {
        val frame = WebpMuxFrame(
            staticWebpBytes = staticWebp("VP8L", byteArrayOf(9, 9)),
            x = 4,
            y = 6,
            width = 100,
            height = 50,
            delayMs = 250,
            disposeToBackground = true,
            blendOver = false,
        )
        val muxed = muxAnimatedWebp(512, 512, loopCount = 3, frames = listOf(frame))!!
        val anmf = chunkPayload(muxed, "ANMF")!!
        assertThat(readInt24Le(anmf, 0)).isEqualTo(2)
        assertThat(readInt24Le(anmf, 3)).isEqualTo(3)
        assertThat(readInt24Le(anmf, 6)).isEqualTo(99)
        assertThat(readInt24Le(anmf, 9)).isEqualTo(49)
        assertThat(readInt24Le(anmf, 12)).isEqualTo(250)
        assertThat(anmf[15].toInt()).isEqualTo(0x03)
        val anim = chunkPayload(muxed, "ANIM")!!
        assertThat(anim[4].toInt()).isEqualTo(3)
    }

    @Test
    fun `lossy alpha frames keep alph before vp8`() {
        val bytes = riff(
            chunk("VP8X", ByteArray(10)),
            chunk("ALPH", byteArrayOf(7, 7, 7)),
            chunk("VP8 ", byteArrayOf(8, 8, 8, 8)),
        )
        val bitstream = extractFrameBitstream(bytes)!!
        assertThat(bitstream.copyOfRange(0, 4).decodeToString()).isEqualTo("ALPH")
        val alphSize = 8 + 3 + 1
        assertThat(bitstream.copyOfRange(alphSize, alphSize + 4).decodeToString()).isEqualTo("VP8 ")
    }

    @Test
    fun `already animated or foreign frames are refused`() {
        val animated = riff(
            chunk("VP8X", byteArrayOf(0x12) + ByteArray(9)),
            chunk("ANIM", ByteArray(6)),
            chunk("ANMF", ByteArray(16)),
        )
        assertThat(extractFrameBitstream(animated)).isNull()
        assertThat(extractFrameBitstream(ByteArray(30))).isNull()
        val frame = WebpMuxFrame(animated, 0, 0, 10, 10, 100, true, false)
        assertThat(muxAnimatedWebp(512, 512, 0, listOf(frame))).isNull()
    }

    @Test
    fun `odd offsets and out of canvas frames are refused`() {
        val bytes = staticWebp("VP8L", byteArrayOf(1, 2))
        val odd = WebpMuxFrame(bytes, x = 1, y = 0, width = 10, height = 10, 100, true, false)
        assertThat(muxAnimatedWebp(512, 512, 0, listOf(odd))).isNull()
        val outside = WebpMuxFrame(bytes, x = 500, y = 0, width = 100, height = 10, 100, true, false)
        assertThat(muxAnimatedWebp(512, 512, 0, listOf(outside))).isNull()
        assertThat(muxAnimatedWebp(512, 512, 0, emptyList())).isNull()
    }

    @Test
    fun `apng normalizer fails soft on plain jvm`() {
        assertThat(ApngStickerNormalizer.normalize(ByteArray(30))).isNull()
        assertThat(ApngStickerNormalizer.normalize(ByteArray(0))).isNull()
    }

    private fun staticWebp(type: String, payload: ByteArray): ByteArray = riff(chunk(type, payload))

    private fun riff(vararg chunks: ByteArray): ByteArray {
        val body = "WEBP".toByteArray(Charsets.US_ASCII) +
            chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        val out = ByteArray(8 + body.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        writeInt32Le(out, 4, body.size)
        body.copyInto(out, 8)
        return out
    }

    private fun chunk(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size + (payload.size and 1))
        type.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        writeInt32Le(out, 4, payload.size)
        payload.copyInto(out, 8)
        return out
    }

    private fun chunkPayload(bytes: ByteArray, wanted: String): ByteArray? {
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val type = bytes.copyOfRange(offset, offset + 4).decodeToString()
            val size = readInt32Le(bytes, offset + 4)
            if (type == wanted) return bytes.copyOfRange(offset + 8, offset + 8 + size)
            offset += 8 + size + (size and 1)
        }
        return null
    }

    private fun readInt24Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun writeInt32Le(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
