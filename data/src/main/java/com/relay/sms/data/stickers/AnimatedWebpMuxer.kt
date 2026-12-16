/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

@file:Suppress("MatchingDeclarationName")

package com.relay.sms.data.stickers

/**
 * Own-code animated WebP muxing (pure JVM, unit-tested): wraps the
 * frame bitstreams of ordinary static WebP files into one animated
 * WebP container (`VP8X` + `ANIM` + one `ANMF` per frame).
 *
 * Android can ENCODE a static WebP (`Bitmap.compress`) but has no
 * animated WebP encoder, and no image library is bundled for one.
 * A static WebP's `VP8L` chunk (lossless, alpha inside) — or its
 * `ALPH` + `VP8 ` chunks (lossy with alpha) — is exactly the frame
 * bitstream an `ANMF` chunk carries, so APNG frames can be
 * re-encoded one by one and muxed here without any native code.
 */

/** One frame to mux: a static WebP's bytes plus placement and timing. */
data class WebpMuxFrame(
    /** A complete static WebP file whose frame bitstream is reused. */
    val staticWebpBytes: ByteArray,
    /** Frame rectangle on the canvas; [x] and [y] must be even. */
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    /** Frame duration in milliseconds. */
    val delayMs: Long,
    /** True: clear the frame rectangle to background after display. */
    val disposeToBackground: Boolean,
    /** True: alpha-blend over the canvas; false: replace it. */
    val blendOver: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is WebpMuxFrame &&
            staticWebpBytes.contentEquals(other.staticWebpBytes) &&
            x == other.x && y == other.y &&
            width == other.width && height == other.height &&
            delayMs == other.delayMs &&
            disposeToBackground == other.disposeToBackground &&
            blendOver == other.blendOver

    override fun hashCode(): Int {
        var result = staticWebpBytes.contentHashCode()
        result = 31 * result + x
        result = 31 * result + y
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + delayMs.hashCode()
        result = 31 * result + disposeToBackground.hashCode()
        result = 31 * result + blendOver.hashCode()
        return result
    }
}

/**
 * Muxes [frames] into an animated WebP of [canvasWidth] x
 * [canvasHeight] looping [loopCount] times (0 = forever), or null
 * when any frame is not a static WebP with a reusable bitstream or
 * the geometry is not representable (odd offsets, out of canvas).
 */
fun muxAnimatedWebp(
    canvasWidth: Int,
    canvasHeight: Int,
    loopCount: Int,
    frames: List<WebpMuxFrame>,
): ByteArray? {
    if (canvasWidth <= 0 || canvasHeight <= 0 || frames.isEmpty()) return null
    val anmfChunks = frames.map { frame ->
        anmfChunk(canvasWidth, canvasHeight, frame) ?: return null
    }
    val body = mutableListOf<Byte>()
    body += "WEBP".toByteArray(Charsets.US_ASCII).toList()
    body += riffChunk("VP8X", vp8xPayload(canvasWidth, canvasHeight)).toList()
    body += riffChunk("ANIM", animPayload(loopCount)).toList()
    for (chunk in anmfChunks) body += chunk.toList()
    val out = ByteArray(8 + body.size)
    "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
    writeInt32Le(out, 4, body.size)
    body.toByteArray().copyInto(out, 8)
    return out
}

/** VP8X payload: alpha + animation flags, then canvas size minus one. */
private fun vp8xPayload(canvasWidth: Int, canvasHeight: Int): ByteArray {
    val payload = ByteArray(VP8X_PAYLOAD_BYTES)
    payload[0] = (VP8X_ALPHA_FLAG or VP8X_ANIMATION_FLAG).toByte()
    writeInt24Le(payload, 4, canvasWidth - 1)
    writeInt24Le(payload, 7, canvasHeight - 1)
    return payload
}

/** ANIM payload: transparent background colour (BGRA), then loop count. */
private fun animPayload(loopCount: Int): ByteArray {
    val payload = ByteArray(ANIM_PAYLOAD_BYTES)
    val loops = loopCount.coerceIn(0, MAX_LOOP_COUNT)
    payload[4] = (loops and 0xFF).toByte()
    payload[5] = ((loops ushr 8) and 0xFF).toByte()
    return payload
}

/** One ANMF chunk: 16-byte frame header plus the frame bitstream chunks. */
private fun anmfChunk(canvasWidth: Int, canvasHeight: Int, frame: WebpMuxFrame): ByteArray? {
    val representable = frame.x >= 0 && frame.y >= 0 && frame.x % 2 == 0 && frame.y % 2 == 0 &&
        frame.width > 0 && frame.height > 0 &&
        frame.x + frame.width <= canvasWidth && frame.y + frame.height <= canvasHeight
    val bitstream = if (representable) extractFrameBitstream(frame.staticWebpBytes) else null
    if (bitstream == null) return null
    val header = ByteArray(ANMF_HEADER_BYTES)
    writeInt24Le(header, 0, frame.x / 2)
    writeInt24Le(header, 3, frame.y / 2)
    writeInt24Le(header, 6, frame.width - 1)
    writeInt24Le(header, 9, frame.height - 1)
    writeInt24Le(header, 12, frame.delayMs.coerceIn(0, MAX_FRAME_DELAY_MS).toInt())
    var flags = 0
    if (frame.disposeToBackground) flags = flags or ANMF_DISPOSE_FLAG
    if (!frame.blendOver) flags = flags or ANMF_NO_BLEND_FLAG
    header[15] = flags.toByte()
    return riffChunk("ANMF", header + bitstream)
}

/**
 * The frame bitstream chunks of a static WebP, headers and padding
 * included: the `VP8L` chunk alone, or `ALPH` followed by `VP8 `.
 * Null when the bytes are not a static WebP carrying either shape
 * (an already-animated WebP is refused — its frames are not ours
 * to re-mux blindly).
 */
internal fun extractFrameBitstream(bytes: ByteArray): ByteArray? {
    var result: ByteArray? = null
    var alph: ByteArray? = null
    var offset = RIFF_HEADER_BYTES
    val eligible = detectStickerFormat(bytes) == StickerImageFormat.WEBP && !isAnimatedWebP(bytes)
    while (eligible && result == null && offset + CHUNK_HEADER_BYTES <= bytes.size) {
        val type = bytes.copyOfRange(offset, offset + 4).decodeToString()
        val size = readInt32Le(bytes, offset + 4)
        val chunkBytes = CHUNK_HEADER_BYTES + size + (size and 1)
        if (size < 0 || offset + chunkBytes > bytes.size) break
        val chunk = bytes.copyOfRange(offset, offset + chunkBytes)
        when (type) {
            "VP8L" -> result = chunk
            "ALPH" -> alph = chunk
            "VP8 " -> result = if (alph != null) alph + chunk else chunk
        }
        offset += chunkBytes
    }
    return result
}

/** One RIFF chunk: type + little-endian size + payload + even padding. */
private fun riffChunk(type: String, payload: ByteArray): ByteArray {
    val out = ByteArray(CHUNK_HEADER_BYTES + payload.size + (payload.size and 1))
    type.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
    writeInt32Le(out, 4, payload.size)
    payload.copyInto(out, CHUNK_HEADER_BYTES)
    return out
}

private fun writeInt24Le(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value and 0xFF).toByte()
    bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
}

private fun writeInt32Le(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value and 0xFF).toByte()
    bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}

private const val VP8X_ALPHA_FLAG = 0x10
private const val VP8X_ANIMATION_FLAG = 0x02
private const val ANMF_DISPOSE_FLAG = 0x01
private const val ANMF_NO_BLEND_FLAG = 0x02
private const val VP8X_PAYLOAD_BYTES = 10
private const val ANIM_PAYLOAD_BYTES = 6
private const val ANMF_HEADER_BYTES = 16
private const val RIFF_HEADER_BYTES = 12
private const val CHUNK_HEADER_BYTES = 8
private const val MAX_LOOP_COUNT = 0xFFFF
private const val MAX_FRAME_DELAY_MS = 0xFFFFFFL
