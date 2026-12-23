/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.media

import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Own-code animated-GIF downscaler for plain MMS.
 *
 * A GIF used to be refused outright when it exceeded the carrier
 * budget ("MMS limit reached"), because JPEG re-encoding would
 * keep only the first frame. This shrinks the GIF itself instead:
 * every frame's palette indices are nearest-neighbour scaled
 * (palette, transparency index, disposal and delays ride along
 * unchanged, so the animation survives), and only when scaling
 * alone cannot reach the budget are frames thinned, with dropped
 * frames' delays merged into the kept frame before them so the
 * timing stays true.
 *
 * Pure JVM, no dependency: a minimal GIF87a/89a parser, LZW
 * decoder and LZW encoder. Anything unparseable returns null and
 * the caller keeps its honest refusal.
 */
object GifDownscale {

    /** Parsed shape, for tests and diagnostics. */
    data class GifInfo(
        val width: Int,
        val height: Int,
        val frameCount: Int,
        val delaysCs: List<Int>,
        val loopCount: Int?,
    )

    private class Frame(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val indices: ByteArray,
        val palette: ByteArray,
        var delayCs: Int,
        val disposal: Int,
        val transparentIndex: Int,
    )

    private class Parsed(
        val width: Int,
        val height: Int,
        val backgroundIndex: Int,
        val globalPalette: ByteArray?,
        val loopCount: Int?,
        val frames: List<Frame>,
    )

    private const val MAX_CANVAS_SIDE = 4096
    private const val MAX_FRAMES = 600
    private const val MAX_TOTAL_INDICES = 80_000_000L
    private const val MIN_LONG_SIDE = 48

    fun info(bytes: ByteArray): GifInfo? = parse(bytes)?.let {
        GifInfo(it.width, it.height, it.frames.size, it.frames.map { f -> f.delayCs }, it.loopCount)
    }

    /**
     * [bytes] shrunk to at most [budgetBytes], animation preserved,
     * or null when it cannot get there (or is not a GIF we parse).
     * Already-fitting input returns as-is.
     */
    @Suppress("LoopWithTooManyJumpStatements")
    fun shrinkToBudget(bytes: ByteArray, budgetBytes: Long): ByteArray? {
        if (budgetBytes <= 0L) return null
        if (bytes.size.toLong() <= budgetBytes) return bytes
        val parsed = parse(bytes)?.takeIf { it.frames.isNotEmpty() } ?: return null
        val ratio = sqrt(budgetBytes.toDouble() / bytes.size.toDouble())
        val startScale = min(1.0, ratio * 1.15)
        // Prefer keeping every frame and scaling down; thin frames
        // only at larger scales once scaling alone is exhausted.
        val attempts = mutableListOf<Pair<Double, Int>>()
        var scale = startScale
        while (scale > 0.05) {
            attempts += scale to 1
            scale *= 0.78
        }
        for (step in intArrayOf(2, 3, 4, 6, 8, 12)) {
            var s = min(1.0, startScale * sqrt(step.toDouble()) * 1.1)
            while (s > 0.05) {
                attempts += s to step
                s *= 0.78
            }
        }
        var best: ByteArray? = null
        for ((attemptScale, frameStep) in attempts) {
            val longSide = max(parsed.width, parsed.height) * attemptScale
            if (longSide < MIN_LONG_SIDE && frameStep > 1) continue
            val candidate = encode(parsed, attemptScale, frameStep, budgetBytes) ?: continue
            if (best == null || candidate.size < best.size) best = candidate
            if (candidate.size.toLong() <= budgetBytes) break
        }
        return best?.takeIf { it.size.toLong() <= budgetBytes }
    }

    // ---- parsing ---------------------------------------------------

    private fun parse(bytes: ByteArray): Parsed? = runCatching {
        val reader = Reader(bytes)
        val header = reader.ascii(6)
        require(header == "GIF87a" || header == "GIF89a") { "not a GIF" }
        val width = reader.u16()
        val height = reader.u16()
        require(width in 1..MAX_CANVAS_SIDE && height in 1..MAX_CANVAS_SIDE) { "canvas" }
        val packed = reader.u8()
        val background = reader.u8()
        reader.u8() // aspect
        val globalPalette = if (packed and 0x80 != 0) {
            reader.bytes(3 * (1 shl ((packed and 0x07) + 1)))
        } else {
            null
        }
        val frames = mutableListOf<Frame>()
        var loopCount: Int? = null
        var delayCs = 0
        var disposal = 0
        var transparentIndex = -1
        var totalIndices = 0L
        while (true) {
            when (reader.u8()) {
                0x3B -> break
                0x21 -> {
                    when (reader.u8()) {
                        0xF9 -> {
                            val block = reader.subBlocks().firstOrNull() ?: ByteArray(0)
                            if (block.size >= 4) {
                                val flags = block[0].toInt() and 0xFF
                                disposal = (flags shr 2) and 0x07
                                delayCs = (block[1].toInt() and 0xFF) or
                                    ((block[2].toInt() and 0xFF) shl 8)
                                transparentIndex = if (flags and 0x01 != 0) {
                                    block[3].toInt() and 0xFF
                                } else {
                                    -1
                                }
                            }
                        }
                        0xFF -> {
                            val blocks = reader.subBlocks()
                            val app = blocks.firstOrNull()?.let { String(it, Charsets.US_ASCII) }
                            if (app != null && app.startsWith("NETSCAPE")) {
                                val sub = blocks.getOrNull(1)
                                if (sub != null && sub.size >= 3 && sub[0].toInt() == 1) {
                                    loopCount = (sub[1].toInt() and 0xFF) or
                                        ((sub[2].toInt() and 0xFF) shl 8)
                                }
                            }
                        }
                        else -> reader.subBlocks()
                    }
                }
                0x2C -> {
                    val left = reader.u16()
                    val top = reader.u16()
                    val frameWidth = reader.u16()
                    val frameHeight = reader.u16()
                    require(frameWidth in 1..MAX_CANVAS_SIDE && frameHeight in 1..MAX_CANVAS_SIDE)
                    val framePacked = reader.u8()
                    val palette = if (framePacked and 0x80 != 0) {
                        reader.bytes(3 * (1 shl ((framePacked and 0x07) + 1)))
                    } else {
                        globalPalette
                    } ?: error("frame without palette")
                    val minCodeSize = reader.u8()
                    val compressed = reader.subBlocks()
                        .fold(ByteArrayOutputStream()) { acc, block -> acc.apply { write(block) } }
                        .toByteArray()
                    var indices = lzwDecode(compressed, minCodeSize, frameWidth * frameHeight)
                        ?: error("LZW decode")
                    if (framePacked and 0x40 != 0) {
                        indices = deinterlace(indices, frameWidth, frameHeight)
                    }
                    totalIndices += indices.size
                    require(totalIndices <= MAX_TOTAL_INDICES) { "too large" }
                    frames += Frame(
                        left, top, frameWidth, frameHeight, indices, palette,
                        delayCs, disposal, transparentIndex,
                    )
                    require(frames.size <= MAX_FRAMES) { "too many frames" }
                    delayCs = 0
                    disposal = 0
                    transparentIndex = -1
                }
                else -> error("unknown block")
            }
        }
        Parsed(width, height, background, globalPalette, loopCount, frames)
    }.getOrNull()

    private class Reader(private val bytes: ByteArray) {
        private var pos = 0

        fun u8(): Int {
            require(pos < bytes.size) { "eof" }
            return bytes[pos++].toInt() and 0xFF
        }

        fun u16(): Int = u8() or (u8() shl 8)

        fun bytes(count: Int): ByteArray {
            require(count >= 0 && pos + count <= bytes.size) { "eof" }
            return bytes.copyOfRange(pos, pos + count).also { pos += count }
        }

        fun ascii(count: Int): String = String(bytes(count), Charsets.US_ASCII)

        fun subBlocks(): List<ByteArray> {
            val blocks = mutableListOf<ByteArray>()
            while (true) {
                val size = u8()
                if (size == 0) return blocks
                blocks += bytes(size)
            }
        }
    }

    private fun deinterlace(indices: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(indices.size)
        val passes = listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)
        var srcRow = 0
        for ((start, step) in passes) {
            var row = start
            while (row < height) {
                indices.copyInto(out, row * width, srcRow * width, (srcRow + 1) * width)
                srcRow++
                row += step
            }
        }
        return out
    }

    /** GIF LZW decode to exactly [expected] palette indices. */
    @Suppress("LoopWithTooManyJumpStatements")
    private fun lzwDecode(data: ByteArray, minCodeSize: Int, expected: Int): ByteArray? {
        if (minCodeSize !in 2..8 || expected <= 0) return null
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        // Prefix/suffix tables: no per-entry array copying.
        val prefix = IntArray(4096) { -1 }
        val suffix = ByteArray(4096)
        fun resetTable() {
            for (i in 0 until clearCode) {
                prefix[i] = -1
                suffix[i] = i.toByte()
            }
            codeSize = minCodeSize + 1
            nextCode = eoiCode + 1
        }
        resetTable()
        val out = ByteArray(expected)
        var outPos = 0
        val stack = ByteArray(4097)
        var bitPos = 0L
        val totalBits = data.size.toLong() * 8
        fun readCode(): Int? {
            if (bitPos + codeSize > totalBits) return null
            var value = 0
            for (i in 0 until codeSize) {
                val bit = bitPos + i
                val byte = data[(bit / 8).toInt()].toInt() and 0xFF
                if (byte shr (bit % 8).toInt() and 1 != 0) value = value or (1 shl i)
            }
            bitPos += codeSize
            return value
        }
        var previous = -1
        var previousFirst: Byte = 0
        decodeLoop@ while (true) {
            val code = readCode() ?: break
            when (code) {
                clearCode -> {
                    resetTable()
                    previous = -1
                }
                eoiCode -> break@decodeLoop
                else -> {
                    var entryCode = code
                    var stackPos = 0
                    if (code == nextCode && previous >= 0) {
                        stack[stackPos++] = previousFirst
                        entryCode = previous
                    } else if (code > nextCode || (code >= nextCode && previous < 0)) {
                        return null // invalid code: not a GIF we parse
                    }
                    var walk = entryCode
                    while (walk >= 0) {
                        stack[stackPos++] = suffix[walk]
                        walk = prefix[walk]
                    }
                    if (outPos + stackPos > expected) return null
                    val first = stack[stackPos - 1]
                    while (stackPos > 0) out[outPos++] = stack[--stackPos]
                    if (previous >= 0 && nextCode < 4096) {
                        prefix[nextCode] = previous
                        suffix[nextCode] = first
                        nextCode++
                        if (nextCode >= (1 shl codeSize) && codeSize < 12) codeSize++
                    }
                    previous = code
                    previousFirst = first
                }
            }
        }
        return out.takeIf { outPos == expected }
    }

    // ---- encoding --------------------------------------------------

    private fun encode(parsed: Parsed, scale: Double, frameStep: Int, budgetBytes: Long): ByteArray? =
        runCatching {
            val outWidth = max(1, (parsed.width * scale).roundToInt())
            val outHeight = max(1, (parsed.height * scale).roundToInt())
            val kept = mutableListOf<Frame>()
            parsed.frames.forEachIndexed { index, frame ->
                if (index % frameStep == 0 || index == parsed.frames.lastIndex) {
                    kept += Frame(
                        frame.left, frame.top, frame.width, frame.height,
                        frame.indices, frame.palette, frame.delayCs,
                        frame.disposal, frame.transparentIndex,
                    )
                } else {
                    kept.lastOrNull()?.let { it.delayCs += frame.delayCs }
                }
            }
            val out = ByteArrayOutputStream()
            out.write("GIF89a".toByteArray(Charsets.US_ASCII))
            out.writeU16(outWidth)
            out.writeU16(outHeight)
            val global = parsed.globalPalette
            if (global != null) {
                out.write(0x80 or (paletteSizeBits(global) - 1))
                out.write(parsed.backgroundIndex)
                out.write(0)
                out.write(global)
            } else {
                out.write(0)
                out.write(0)
                out.write(0)
            }
            parsed.loopCount?.let { loop ->
                out.write(0x21)
                out.write(0xFF)
                out.write(11)
                out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
                out.write(3)
                out.write(1)
                out.writeU16(loop)
                out.write(0)
            }
            for (frame in kept) {
                // Early abort: a candidate already over budget
                // only grows; do not encode the remaining frames.
                if (out.size() > budgetBytes) return@runCatching null
                val left = floor(frame.left * scale).toInt().coerceIn(0, outWidth - 1)
                val top = floor(frame.top * scale).toInt().coerceIn(0, outHeight - 1)
                val right = ceil((frame.left + frame.width) * scale).toInt()
                    .coerceIn(left + 1, outWidth)
                val bottom = ceil((frame.top + frame.height) * scale).toInt()
                    .coerceIn(top + 1, outHeight)
                val frameWidth = right - left
                val frameHeight = bottom - top
                val scaled = ByteArray(frameWidth * frameHeight)
                for (y in 0 until frameHeight) {
                    val srcY = min(
                        frame.height - 1,
                        ((top + y + 0.5) / scale - frame.top).toInt().coerceAtLeast(0),
                    )
                    for (x in 0 until frameWidth) {
                        val srcX = min(
                            frame.width - 1,
                            ((left + x + 0.5) / scale - frame.left).toInt().coerceAtLeast(0),
                        )
                        scaled[y * frameWidth + x] = frame.indices[srcY * frame.width + srcX]
                    }
                }
                // Graphic control: disposal + delay + transparency.
                out.write(0x21)
                out.write(0xF9)
                out.write(4)
                val flags = (frame.disposal and 0x07 shl 2) or
                    if (frame.transparentIndex >= 0) 1 else 0
                out.write(flags)
                out.writeU16(frame.delayCs.coerceIn(0, 0xFFFF))
                out.write(if (frame.transparentIndex >= 0) frame.transparentIndex else 0)
                out.write(0)
                // Image descriptor; a local palette only when it
                // differs from the global one.
                out.write(0x2C)
                out.writeU16(left)
                out.writeU16(top)
                out.writeU16(frameWidth)
                out.writeU16(frameHeight)
                val local = frame.palette.takeIf { global == null || !it.contentEquals(global) }
                if (local != null) {
                    out.write(0x80 or (paletteSizeBits(local) - 1))
                    out.write(local)
                } else {
                    out.write(0)
                }
                val minCodeSize = max(2, paletteSizeBits(frame.palette))
                out.write(minCodeSize)
                val compressed = lzwEncode(scaled, minCodeSize)
                var offset = 0
                while (offset < compressed.size) {
                    val chunk = min(255, compressed.size - offset)
                    out.write(chunk)
                    out.write(compressed, offset, chunk)
                    offset += chunk
                }
                out.write(0)
            }
            out.write(0x3B)
            out.toByteArray()
        }.getOrNull()

    /** Bits for a palette's colour count (palette is 3 bytes/colour). */
    private fun paletteSizeBits(palette: ByteArray): Int {
        var colours = max(2, palette.size / 3)
        var bits = 1
        while ((1 shl bits) < colours) bits++
        return bits.coerceIn(1, 8)
    }

    /** GIF LZW encode of palette [indices]. */
    private fun lzwEncode(indices: ByteArray, minCodeSize: Int): ByteArray {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        val dictionary = HashMap<Long, Int>()

        // Key packs (prefix code, next index): prefix < 4096, index < 256.
        fun key(prefix: Int, index: Int): Long = prefix.toLong() * 256 + index
        val writer = BitWriter()
        writer.write(clearCode, codeSize)
        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val index = indices[i].toInt() and 0xFF
            val existing = dictionary[key(prefix, index)]
            if (existing != null) {
                prefix = existing
            } else {
                writer.write(prefix, codeSize)
                if (nextCode < 4096) {
                    dictionary[key(prefix, index)] = nextCode++
                    if (nextCode > (1 shl codeSize) && codeSize < 12) codeSize++
                } else {
                    writer.write(clearCode, codeSize)
                    dictionary.clear()
                    codeSize = minCodeSize + 1
                    nextCode = eoiCode + 1
                }
                prefix = index
            }
        }
        writer.write(prefix, codeSize)
        writer.write(eoiCode, codeSize)
        return writer.finish()
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var accumulator = 0
        private var bits = 0

        fun write(code: Int, codeSize: Int) {
            accumulator = accumulator or (code shl bits)
            bits += codeSize
            while (bits >= 8) {
                out.write(accumulator and 0xFF)
                accumulator = accumulator ushr 8
                bits -= 8
            }
        }

        fun finish(): ByteArray {
            if (bits > 0) out.write(accumulator and 0xFF)
            return out.toByteArray()
        }
    }

    private fun ByteArrayOutputStream.writeU16(value: Int) {
        write(value and 0xFF)
        write(value shr 8 and 0xFF)
    }
}
