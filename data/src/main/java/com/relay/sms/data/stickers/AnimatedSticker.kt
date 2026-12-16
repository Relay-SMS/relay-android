/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

/**
 * Animated-sticker detection from container headers only (pure JVM):
 * an animated WebP carries the VP8X animation flag and/or an `ANIM`
 * chunk; an APNG carries an `acTL` chunk before the first `IDAT`.
 * The importer uses this to never flatten: statics normalize by
 * resizing, an oversized APNG converts to animated WebP, and
 * animated WebP / .tgs import with their bytes preserved.
 */

/** True when [bytes] is an animated WebP or an APNG. */
fun isAnimatedSticker(bytes: ByteArray): Boolean = when (detectStickerFormat(bytes)) {
    StickerImageFormat.WEBP -> isAnimatedWebP(bytes)
    StickerImageFormat.PNG -> isApng(bytes)
    StickerImageFormat.TGS -> true
    StickerImageFormat.GIF -> gifFrameCount(bytes) > 1
    StickerImageFormat.JPEG -> false
    null -> false
}

/** True when a WebP's VP8X header sets the animation flag or an `ANIM` chunk is present. */
fun isAnimatedWebP(bytes: ByteArray): Boolean {
    if (bytes.size < 21) return false
    val firstChunk = bytes.copyOfRange(12, 16).decodeToString()
    if (firstChunk == "VP8X" && (bytes[20].toInt() and VP8X_ANIMATION_FLAG) != 0) return true
    return webpChunks(bytes).any { it == "ANIM" }
}

/** True when a PNG carries an `acTL` chunk before its first `IDAT` (the APNG marker). */
fun isApng(bytes: ByteArray): Boolean {
    for ((type, _) in pngChunks(bytes)) {
        if (type == "acTL") return true
        if (type == "IDAT" || type == "IEND") return false
    }
    return false
}

/** The chunk type names of a WebP RIFF container, in order (best effort). */
internal fun webpChunks(bytes: ByteArray): List<String> {
    val chunks = mutableListOf<String>()
    var offset = RIFF_HEADER_BYTES
    while (offset + CHUNK_HEADER_BYTES <= bytes.size) {
        chunks += bytes.copyOfRange(offset, offset + 4).decodeToString()
        val size = readInt32Le(bytes, offset + 4)
        if (size < 0) break
        // Chunk payloads are padded to an even length.
        offset += CHUNK_HEADER_BYTES + size + (size and 1)
    }
    return chunks
}

/**
 * The chunks of a PNG as (type, data) pairs, in order. Stops at the
 * first truncated chunk — a malformed tail never throws.
 */
internal fun pngChunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
    val chunks = mutableListOf<Pair<String, ByteArray>>()
    var offset = PNG_SIGNATURE_BYTES
    var done = false
    while (!done && offset + CHUNK_HEADER_BYTES <= bytes.size) {
        val length = readInt32Be(bytes, offset)
        if (length < 0 || offset + CHUNK_HEADER_BYTES + length + CRC_BYTES > bytes.size) {
            done = true
        } else {
            val type = bytes.copyOfRange(offset + 4, offset + 8).decodeToString()
            val data = bytes.copyOfRange(offset + CHUNK_HEADER_BYTES, offset + CHUNK_HEADER_BYTES + length)
            chunks += type to data
            offset += CHUNK_HEADER_BYTES + length + CRC_BYTES
            done = type == "IEND"
        }
    }
    return chunks
}

internal fun readInt32Be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

internal fun readInt32Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private const val VP8X_ANIMATION_FLAG = 0x02
private const val RIFF_HEADER_BYTES = 12
private const val PNG_SIGNATURE_BYTES = 8
private const val CHUNK_HEADER_BYTES = 8
private const val CRC_BYTES = 4

/** Best-effort GIF image-descriptor count (0x2C at block starts is not scanned naively). */
fun gifFrameCount(bytes: ByteArray): Int {
    var frames = 0
    if (bytes.size >= 13) {
        var i = 13
        val packed = bytes[10].toInt() and 0xFF
        if ((packed and 0x80) != 0) i += 3 * (1 shl ((packed and 0x07) + 1))
        var done = false
        fun skipSubBlocks(): Boolean {
            var ok = true
            var ended = false
            while (ok && !ended && i < bytes.size) {
                val n = bytes[i].toInt() and 0xFF
                i++
                if (n == 0) {
                    ended = true
                } else {
                    i += n
                    ok = i <= bytes.size
                }
            }
            return ok && ended
        }
        while (!done && i < bytes.size) {
            when (bytes[i].toInt() and 0xFF) {
                0x3B -> done = true
                0x21 -> {
                    i += 2
                    done = !skipSubBlocks()
                }
                0x2C -> {
                    if (i + 10 > bytes.size) {
                        done = true
                    } else {
                        frames++
                        val ip = bytes[i + 9].toInt() and 0xFF
                        i += 10
                        if ((ip and 0x80) != 0) i += 3 * (1 shl ((ip and 0x07) + 1))
                        if (i >= bytes.size) {
                            done = true
                        } else {
                            i++
                            done = !skipSubBlocks()
                        }
                    }
                }
                else -> done = true
            }
        }
    }
    return frames
}
