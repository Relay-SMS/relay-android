/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.data.media

/**
 * What an image header says about transparency — the signal that
 * tells a sticker from a small photo. Kristin 2026-12-28: two
 * bunny greeting-card images Maria sent back-to-back in a plain
 * SMS group did not stack. The carrier/sender had downscaled
 * them inside the 512px sticker canvas, so the shape-only rule
 * read both as stickers (bare Fit render, no save disc, never
 * groupable). A sticker floats on the thread background and
 * MUST be transparent (Relay's own sticker validation requires
 * it); a greeting card is opaque edge to edge. Size alone
 * cannot tell them apart — transparency can.
 */
enum class ImageTransparency {
    /** Definitively no alpha channel and no animation: a photo. */
    OPAQUE,

    /**
     * An alpha channel (or tRNS transparency) is declared. The
     * pixels may still all be opaque (a screenshot flattened
     * into RGBA) — the caller pixel-scans sticker-sized images
     * before calling this a sticker.
     */
    ALPHA,

    /**
     * Animated (APNG `acTL`, WebP VP8X animation flag): renders
     * and groups like a sticker/GIF, never inside a photo stack,
     * whatever its opacity — an animation behind a stack front
     * would play unseen.
     */
    ANIMATED,

    /** Unreadable or truncated before the verdict: no evidence. */
    UNKNOWN,
}

/**
 * PNG header transparency from a byte prefix (the caller reads
 * enough to walk the pre-IDAT chunks; 64 KiB covers PLTE+tRNS
 * with room to spare). Colour types 4/6 declare an alpha
 * channel; types 0/2/3 carry transparency only in a `tRNS`
 * chunk (palette: any entry below opaque; grey/RGB: the chunk
 * names one transparent sample, so its presence counts).
 * An `acTL` chunk before IDAT is an APNG. The walk stops at
 * IDAT/IEND — a `tRNS` after IDAT is not a real chunk.
 * Pure JVM, mirroring the desktop `pngDimensions` alpha arm.
 */
@Suppress("ReturnCount") // Guard-clause chunk walk; each exit is a verdict.
fun probePngTransparency(bytes: ByteArray): ImageTransparency {
    if (bytes.size < PNG_IHDR_END || !bytes.startsWith(PNG_SIGNATURE)) {
        return ImageTransparency.UNKNOWN
    }
    if (!bytes.chunkTypeAt(PNG_SIGNATURE_BYTES).contentEquals(IHDR_MAGIC)) {
        return ImageTransparency.UNKNOWN
    }
    val colourType = bytes[PNG_COLOUR_TYPE_OFFSET].toInt() and 0xFF
    var offset = PNG_IHDR_END
    var scanned = 0
    while (scanned < MAX_HEADER_CHUNKS) {
        if (offset + CHUNK_HEADER_BYTES > bytes.size) {
            // Ran out of prefix before IDAT: an alpha channel is
            // already proven by the colour type, anything else
            // could still hide a tRNS/acTL — no verdict.
            return if (colourType == 4 || colourType == 6) {
                ImageTransparency.ALPHA
            } else {
                ImageTransparency.UNKNOWN
            }
        }
        val length = bytes.intAt(offset)
        if (length < 0) return ImageTransparency.UNKNOWN
        val type = bytes.chunkTypeAt(offset)
        when {
            type.contentEquals(IDAT_MAGIC) || type.contentEquals(IEND_MAGIC) ->
                return if (colourType == 4 || colourType == 6) {
                    ImageTransparency.ALPHA
                } else {
                    ImageTransparency.OPAQUE
                }
            type.contentEquals(ACTL_MAGIC) -> return ImageTransparency.ANIMATED
            type.contentEquals(TRNS_MAGIC) -> {
                val verdict = trnsVerdict(bytes, offset, length, colourType)
                if (verdict != null) return verdict
            }
        }
        // Long arithmetic: a crafted length near Int.MAX_VALUE
        // would overflow the Int sum negative and walk backwards.
        if (offset.toLong() + CHUNK_HEADER_BYTES + length + CHUNK_CRC_BYTES >
            bytes.size
        ) {
            return if (colourType == 4 || colourType == 6) {
                ImageTransparency.ALPHA
            } else {
                ImageTransparency.UNKNOWN
            }
        }
        offset += CHUNK_HEADER_BYTES + length + CHUNK_CRC_BYTES
        scanned++
    }
    return ImageTransparency.UNKNOWN
}

/** The verdict a `tRNS` chunk proves, or null to keep walking. */
private fun trnsVerdict(
    bytes: ByteArray,
    offset: Int,
    length: Int,
    colourType: Int,
): ImageTransparency? {
    val dataStart = offset + CHUNK_HEADER_BYTES
    if (dataStart.toLong() + length > bytes.size) {
        return ImageTransparency.UNKNOWN
    }
    return when (colourType) {
        // Palette: transparency only when an entry is below opaque.
        3 -> if ((0 until length).any { (bytes[dataStart + it].toInt() and 0xFF) < 0xFF }) {
            ImageTransparency.ALPHA
        } else {
            null
        }
        // Grey / RGB: one transparent sample value.
        0, 2 -> if (length > 0) ImageTransparency.ALPHA else null
        else -> null
    }
}

/**
 * WebP header transparency from a byte prefix: lossy `VP8 `
 * has no alpha at all; `VP8L` packs an alpha-used bit;
 * `VP8X` flags carry alpha (bit 4) and animation (bit 1).
 * Pure JVM, mirroring the desktop `webpDimensions` alpha arm.
 */
fun probeWebpTransparency(bytes: ByteArray): ImageTransparency {
    if (bytes.size < WEBP_HEADER_BYTES ||
        !bytes.startsWith(RIFF_MAGIC) ||
        !bytes.copyOfRange(WEBP_MAGIC_OFFSET, WEBP_MAGIC_OFFSET + 4)
            .contentEquals(WEBP_MAGIC)
    ) {
        return ImageTransparency.UNKNOWN
    }
    // The WebP chunk type sits at byte 12 directly (RIFF size at
    // 4, "WEBP" at 8) — unlike a PNG chunk, whose type follows
    // its length field. Reading it through the PNG helper
    // compared the chunk-size bytes instead and verdicted every
    // WebP UNKNOWN.
    val chunkType = bytes.typeAt(WEBP_CHUNK_TYPE_OFFSET)
    return when {
        chunkType.contentEquals(VP8_MAGIC) ->
            ImageTransparency.OPAQUE
        chunkType.contentEquals(VP8L_MAGIC) -> {
            val packed = bytes.intLeAt(VP8L_PACKED_OFFSET)
            if (((packed ushr 28) and 0x01) == 1) {
                ImageTransparency.ALPHA
            } else {
                ImageTransparency.OPAQUE
            }
        }
        chunkType.contentEquals(VP8X_MAGIC) -> {
            val flags = bytes[VP8X_FLAGS_OFFSET].toInt() and 0xFF
            when {
                flags and VP8X_ANIMATION_FLAG != 0 -> ImageTransparency.ANIMATED
                flags and VP8X_ALPHA_FLAG != 0 -> ImageTransparency.ALPHA
                else -> ImageTransparency.OPAQUE
            }
        }
        else -> ImageTransparency.UNKNOWN
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)

/** The 4-byte chunk type of the chunk whose length field sits at [offset]. */
private fun ByteArray.chunkTypeAt(offset: Int): ByteArray =
    typeAt(offset + CHUNK_LENGTH_BYTES)

/** The 4 type bytes starting exactly at [offset]. */
private fun ByteArray.typeAt(offset: Int): ByteArray =
    copyOfRange(offset, offset + CHUNK_LENGTH_BYTES)

private fun ByteArray.intAt(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 24) or
        ((this[offset + 1].toInt() and 0xFF) shl 16) or
        ((this[offset + 2].toInt() and 0xFF) shl 8) or
        (this[offset + 3].toInt() and 0xFF)

private fun ByteArray.intLeAt(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)

/** Signature (8) + IHDR length/type (8) + data (13) + CRC (4). */
private const val PNG_IHDR_END = 33
private const val PNG_SIGNATURE_BYTES = 8
private const val PNG_COLOUR_TYPE_OFFSET = 25
private const val CHUNK_LENGTH_BYTES = 4
private const val CHUNK_HEADER_BYTES = 8
private const val CHUNK_CRC_BYTES = 4

/** tRNS/acTL sit among the first chunks; bound the walk. */
private const val MAX_HEADER_CHUNKS = 32

private const val WEBP_HEADER_BYTES = 30
private const val WEBP_MAGIC_OFFSET = 8
private const val WEBP_CHUNK_TYPE_OFFSET = 12
private const val VP8L_PACKED_OFFSET = 21
private const val VP8X_FLAGS_OFFSET = 20
private const val VP8X_ANIMATION_FLAG = 0x02
private const val VP8X_ALPHA_FLAG = 0x10

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val IHDR_MAGIC = "IHDR".toByteArray(Charsets.US_ASCII)
private val IDAT_MAGIC = "IDAT".toByteArray(Charsets.US_ASCII)
private val IEND_MAGIC = "IEND".toByteArray(Charsets.US_ASCII)
private val ACTL_MAGIC = "acTL".toByteArray(Charsets.US_ASCII)
private val TRNS_MAGIC = "tRNS".toByteArray(Charsets.US_ASCII)
private val RIFF_MAGIC = "RIFF".toByteArray(Charsets.US_ASCII)
private val WEBP_MAGIC = "WEBP".toByteArray(Charsets.US_ASCII)
private val VP8_MAGIC = "VP8 ".toByteArray(Charsets.US_ASCII)
private val VP8L_MAGIC = "VP8L".toByteArray(Charsets.US_ASCII)
private val VP8X_MAGIC = "VP8X".toByteArray(Charsets.US_ASCII)
