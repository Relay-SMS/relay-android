/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import java.util.zip.CRC32

/**
 * Own-code APNG parsing (pure JVM, unit-tested): splits an animated
 * PNG into its frames so the app module can composite and loop them
 * (Android's `BitmapFactory` only ever shows the default image).
 *
 * Each frame is rebuilt as a standalone PNG — signature, an IHDR
 * carrying the frame's own size, the shared pre-IDAT chunks
 * (palette, transparency, gamma…), the frame's image data as IDAT
 * (from `IDAT` for the default image when it is frame 0, from
 * `fdAT` with its sequence number stripped otherwise), and IEND —
 * so a plain PNG decoder can decode every frame. The frame's
 * position, delay, dispose and blend operations ride along for the
 * compositor.
 */

/** How a frame's rectangle is cleared before the next frame (APNG dispose op). */
enum class ApngDisposeOp { NONE, BACKGROUND, PREVIOUS }

/** How a frame is composited onto the canvas (APNG blend op). */
enum class ApngBlendOp { SOURCE, OVER }

/** One APNG frame: a standalone PNG plus its placement and timing. */
data class ApngFrame(
    val pngBytes: ByteArray,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    /** Frame delay in milliseconds (never below [MIN_FRAME_DELAY_MS]). */
    val delayMs: Long,
    val disposeOp: ApngDisposeOp,
    val blendOp: ApngBlendOp,
) {
    override fun equals(other: Any?): Boolean =
        other is ApngFrame &&
            pngBytes.contentEquals(other.pngBytes) &&
            x == other.x && y == other.y &&
            width == other.width && height == other.height &&
            delayMs == other.delayMs &&
            disposeOp == other.disposeOp && blendOp == other.blendOp

    override fun hashCode(): Int {
        var result = pngBytes.contentHashCode()
        result = 31 * result + x
        result = 31 * result + y
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + delayMs.hashCode()
        result = 31 * result + disposeOp.hashCode()
        result = 31 * result + blendOp.hashCode()
        return result
    }
}

/**
 * True when an APNG with [loopCount] plays (0 = loop forever, the
 * Signal sticker norm) has finished after [loopsCompleted] full
 * passes. A forever loop is never finished.
 */
fun apngLoopFinished(loopCount: Int, loopsCompleted: Int): Boolean =
    loopCount > 0 && loopsCompleted >= loopCount

/** A parsed APNG: canvas size, loop count (0 = forever) and frames in order. */
data class ApngAnimation(
    val width: Int,
    val height: Int,
    val loopCount: Int,
    val frames: List<ApngFrame>,
)

/**
 * Parses [bytes] as an APNG, or null when it is not one (no `acTL`
 * before `IDAT`, no frames, a frame with no image data, or a
 * truncated chunk list). Lenient about sequence numbers: frames
 * are taken in file order, which is the order every encoder writes.
 */
fun parseApng(bytes: ByteArray): ApngAnimation? {
    if (detectStickerFormat(bytes) != StickerImageFormat.PNG) return null
    val chunks = pngChunks(bytes)
    val ihdr = chunks.firstOrNull { it.first == "IHDR" }?.second
        ?.takeIf { it.size >= IHDR_BYTES } ?: return null
    val canvasWidth = readInt32Be(ihdr, 0)
    val canvasHeight = readInt32Be(ihdr, 4)
    if (canvasWidth <= 0 || canvasHeight <= 0) return null
    val builder = ApngBuilder(ihdr)
    for ((type, data) in chunks) {
        builder.onChunk(type, data)
    }
    return builder.build(canvasWidth, canvasHeight)
}

/** Accumulates APNG chunks into frames; see [parseApng]. */
private class ApngBuilder(private val ihdr: ByteArray) {
    private var loopCount = 0
    private var sawActl = false
    private var sawIdat = false
    private val sharedChunks = mutableListOf<Pair<String, ByteArray>>()
    private val frames = mutableListOf<ApngFrame>()
    private var pendingControl: FrameControl? = null
    private var pendingData = mutableListOf<ByteArray>()

    fun onChunk(type: String, data: ByteArray) {
        when (type) {
            "IHDR", "IEND" -> Unit
            "acTL" -> onActl(data)
            "fcTL" -> onFctl(data)
            "IDAT" -> onIdat(data)
            "fdAT" -> onFdat(data)
            else -> if (!sawIdat) sharedChunks += type to data
        }
    }

    fun build(canvasWidth: Int, canvasHeight: Int): ApngAnimation? {
        flushFrame()
        if (!sawActl || frames.isEmpty()) return null
        return ApngAnimation(canvasWidth, canvasHeight, loopCount, frames)
    }

    private fun onActl(data: ByteArray) {
        if (sawIdat || data.size < ACTL_BYTES) return
        sawActl = true
        loopCount = readInt32Be(data, 4)
    }

    private fun onFctl(data: ByteArray) {
        flushFrame()
        pendingControl = parseFrameControl(data)
        pendingData = mutableListOf()
    }

    private fun onIdat(data: ByteArray) {
        // The default image is frame 0 only when an fcTL preceded it;
        // otherwise it is a still poster and takes no part.
        if (pendingControl != null && frames.isEmpty()) pendingData += data
        sawIdat = true
    }

    private fun onFdat(data: ByteArray) {
        // fdAT payload: 4-byte sequence number, then IDAT-shaped data.
        if (pendingControl != null && data.size > SEQUENCE_BYTES) {
            pendingData += data.copyOfRange(SEQUENCE_BYTES, data.size)
        }
    }

    private fun flushFrame() {
        val control = pendingControl ?: return
        if (pendingData.isNotEmpty()) {
            frames += ApngFrame(
                pngBytes = rebuildFramePng(control, pendingData),
                x = control.x,
                y = control.y,
                width = control.width,
                height = control.height,
                delayMs = control.delayMs,
                disposeOp = control.disposeOp,
                blendOp = control.blendOp,
            )
        }
        pendingControl = null
        pendingData = mutableListOf()
    }

    /** Signature + frame-sized IHDR + shared chunks + IDATs + IEND, CRCs recomputed. */
    private fun rebuildFramePng(control: FrameControl, idatParts: List<ByteArray>): ByteArray {
        val frameIhdr = ihdr.copyOf()
        writeInt32Be(frameIhdr, 0, control.width)
        writeInt32Be(frameIhdr, 4, control.height)
        val out = mutableListOf<Byte>()
        out += PNG_SIGNATURE.toList()
        out += pngChunk("IHDR", frameIhdr).toList()
        for ((type, data) in sharedChunks) out += pngChunk(type, data).toList()
        for (part in idatParts) out += pngChunk("IDAT", part).toList()
        out += pngChunk("IEND", ByteArray(0)).toList()
        return out.toByteArray()
    }
}

/** The parsed fields of one `fcTL` chunk. */
private data class FrameControl(
    val width: Int,
    val height: Int,
    val x: Int,
    val y: Int,
    val delayMs: Long,
    val disposeOp: ApngDisposeOp,
    val blendOp: ApngBlendOp,
)

private fun parseFrameControl(data: ByteArray): FrameControl? {
    if (data.size < FCTL_BYTES) return null
    val width = readInt32Be(data, 4)
    val height = readInt32Be(data, 8)
    if (width <= 0 || height <= 0) return null
    val delayNum = readInt16Be(data, 20)
    val delayDen = readInt16Be(data, 22).takeIf { it > 0 } ?: DEFAULT_DELAY_DEN
    val delayMs = (delayNum.toLong() * 1000L / delayDen).coerceAtLeast(MIN_FRAME_DELAY_MS)
    return FrameControl(
        width = width,
        height = height,
        x = readInt32Be(data, 12).coerceAtLeast(0),
        y = readInt32Be(data, 16).coerceAtLeast(0),
        delayMs = delayMs,
        disposeOp = when (data[24].toInt()) {
            1 -> ApngDisposeOp.BACKGROUND
            2 -> ApngDisposeOp.PREVIOUS
            else -> ApngDisposeOp.NONE
        },
        blendOp = if (data[25].toInt() == 1) ApngBlendOp.OVER else ApngBlendOp.SOURCE,
    )
}

/** One PNG chunk: length + type + data + CRC32(type + data). */
private fun pngChunk(type: String, data: ByteArray): ByteArray {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(data)
    val out = ByteArray(8 + data.size + 4)
    writeInt32Be(out, 0, data.size)
    typeBytes.copyInto(out, 4)
    data.copyInto(out, 8)
    writeInt32Be(out, 8 + data.size, crc.value.toInt())
    return out
}

private fun readInt16Be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun writeInt32Be(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value ushr 24).toByte()
    bytes[offset + 1] = (value ushr 16).toByte()
    bytes[offset + 2] = (value ushr 8).toByte()
    bytes[offset + 3] = value.toByte()
}

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private const val IHDR_BYTES = 13
private const val ACTL_BYTES = 8
private const val FCTL_BYTES = 26
private const val SEQUENCE_BYTES = 4
private const val DEFAULT_DELAY_DEN = 100
private const val MIN_FRAME_DELAY_MS = 10L
