/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.security.MessageDigest

/**
 * Round 74 — the profile avatar's size and validity rules
 * (pure Kotlin, no Android APIs — the Bitmap resize itself
 * lives in [com.relay.sms.profile.OwnProfileRepository],
 * which is the only place that touches `android.graphics`).
 *
 * Two sizes, for two jobs:
 * - the STORED avatar: the picked image resized/cropped to a
 *   square of at most [MAX_AVATAR_PX] px, JPEG quality
 *   [STORED_JPEG_QUALITY] — the file in filesDir and the
 *   image the Settings screen shows. Small enough to keep
 *   (tens of KB), big enough to look sharp at 96 dp.
 * - the THUMBNAIL: the stored avatar downscaled to
 *   [THUMBNAIL_PX] px, JPEG quality [THUMBNAIL_JPEG_QUALITY]
 *   — the bytes that travel to peers in
 *   [ProfileAvatarChunkPacket] chunks. At 96 px a JPEG face
 *   is ~2–4 KB, so a transfer is ~20–30 data-SMS segments,
 *   once per profile change. The thumbnail is what peers
 *   store (`peer_avatars/<canonical>.jpg`); the full-size
 *   stored avatar never leaves the phone.
 *
 * A picked image that fails validation is a soft failure:
 * the repository reports it and keeps the previous avatar —
 * the user sees "That image couldn't be used" instead of a
 * crash or a silently dead avatar.
 */
object ProfileAvatarCodec {

    /** The stored avatar is at most this many px on a side (square crop). */
    const val MAX_AVATAR_PX: Int = 512

    /** The transmitted thumbnail is this many px on a side (square crop). */
    const val THUMBNAIL_PX: Int = 96

    /** JPEG quality for the stored avatar file. */
    const val STORED_JPEG_QUALITY: Int = 85

    /** JPEG quality for the transmitted thumbnail. */
    const val THUMBNAIL_JPEG_QUALITY: Int = 70

    /**
     * Largest thumbnail that may travel: a 96 px JPEG at
     * quality 70 is ~2–4 KB in practice; 8 KB is the hard cap
     * (71 chunks × 117 bytes — see
     * [ProfileAvatarChunkPacket.MAX_CHUNKS]). A thumbnail
     * over this is re-encoded smaller by the repository
     * instead of being sent — never truncated mid-JPEG.
     */
    const val MAX_THUMBNAIL_BYTES: Int = 8 * 1024

    /**
     * The size a thumbnail is actually encoded to before it
     * travels: at most ~26 chunk data SMS instead of up to
     * 71. The transfer is all-or-nothing (every chunk must
     * arrive), and a long rapid burst is exactly what
     * carriers and the telephony queue drop — names (one
     * packet) synced while avatars (dozens of packets)
     * never landed. A 96 px face at the lower ladder
     * qualities still reads clearly at avatar sizes. The
     * repository regenerates a stored thumbnail over this
     * target on snapshot; [MAX_THUMBNAIL_BYTES] remains the
     * receive/linked-device acceptance cap.
     */
    const val TARGET_THUMBNAIL_BYTES: Int = 3 * 1024

    /** Largest stored avatar file the repository will write. */
    const val MAX_STORED_BYTES: Int = 512 * 1024

    /**
     * Largest picked image the repository will even try to
     * decode (a phone photo is megabytes — the pick is
     * accepted and downscaled, not rejected for being big;
     * only the WRITTEN file is capped at [MAX_STORED_BYTES]).
     */
    const val MAX_PICK_BYTES: Int = 32 * 1024 * 1024

    /** A display name is at most this many characters (a stored name is capped here). */
    const val MAX_DISPLAY_NAME_CHARS: Int = 50

    /**
     * Decode target for a picked image: the repository decodes
     * with a power-of-two sample size toward this many px on
     * the longest side (2× [MAX_AVATAR_PX], so the square crop
     * still has pixels to spare) instead of decoding a
     * multi-megapixel photo at full size — a 5 MB / 8000 px
     * pick must never allocate a full-res bitmap.
     */
    const val DECODE_TARGET_PX: Int = 2 * MAX_AVATAR_PX

    /**
     * JPEG quality ladder for the stored avatar: start at
     * [STORED_JPEG_QUALITY] and step down until the file fits
     * [MAX_STORED_BYTES] — re-encode smaller, never reject a
     * valid pick for size and never truncate mid-JPEG.
     */
    val STORED_QUALITY_LADDER: List<Int> = listOf(STORED_JPEG_QUALITY, 70, 50, 30)

    /** JPEG quality ladder for the thumbnail, until it fits [TARGET_THUMBNAIL_BYTES]. */
    val THUMBNAIL_QUALITY_LADDER: List<Int> = listOf(THUMBNAIL_JPEG_QUALITY, 50, 35, 25)

    /**
     * The power-of-two `inSampleSize` that brings a
     * [srcWidth]×[srcHeight] image's longest side to at most
     * about [targetPx] (BitmapFactory semantics: the decoded
     * size is the source divided by the sample size, rounded
     * up). Never below 1 (no upscaling), and a non-positive
     * source dimension (undecodable bounds) yields 1. Pure.
     */
    fun decodeSampleSize(srcWidth: Int, srcHeight: Int, targetPx: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetPx <= 0) return 1
        var sample = 1
        var longest = maxOf(srcWidth, srcHeight)
        while (longest / 2 >= targetPx) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * Whether [bytes] look like an image we will store or
     * transmit: a JPEG (FFD8), PNG, or WebP magic, and within
     * the pick cap ([MAX_PICK_BYTES]). The magic check is the
     * whole validation — a picked file with the wrong bytes
     * is not an image, and a truncated JPEG still decodes (or
     * fails) at the Bitmap step, where the repository fails
     * soft. Never throws.
     */
    fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_PICK_BYTES) return false
        val isJpeg = bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        val isPng = bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        val isWebP = bytes.size >= 12 &&
            bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
        return isJpeg || isPng || isWebP
    }

    /**
     * The avatar hash: the first 8 bytes of the SHA-256 of
     * the thumbnail bytes, as 16 lowercase hex chars — the
     * value that rides the [ProfilePacket] and the
     * [com.relay.sms.data.local.datastore.OwnProfileStore].
     * The same bytes always hash the same way, so a peer
     * that already holds this hash skips the chunk transfer.
     */
    fun avatarHashHex(thumbnailBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(thumbnailBytes)
        return digest.copyOfRange(0, ProfilePacket.AVATAR_HASH_BYTES)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** The display name as stored: trimmed, capped at [MAX_DISPLAY_NAME_CHARS] chars. */
    fun normalizeDisplayName(name: String?): String? {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return trimmed.take(MAX_DISPLAY_NAME_CHARS)
    }
}
