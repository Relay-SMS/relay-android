/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 74 — profile sync: the avatar codec's gates — the
 * image-magic validation, the deterministic hash, and the
 * display-name normalization. Bitmap work (crop / resize) is
 * Android-only and stays untested here.
 */
class ProfileAvatarCodecTest {

    @Test
    fun `a JPEG magic passes and anything else fails`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertThat(ProfileAvatarCodec.isValidImageBytes(jpeg)).isTrue()
        assertThat(ProfileAvatarCodec.isValidImageBytes(byteArrayOf(1, 2, 3))).isFalse()
        assertThat(ProfileAvatarCodec.isValidImageBytes(byteArrayOf())).isFalse()
    }

    @Test
    fun `a PNG magic passes`() {
        val png = byteArrayOf(
            0x89.toByte(),
            0x50.toByte(),
            0x4E.toByte(),
            0x47.toByte(),
            0x0D.toByte(),
            0x0A.toByte(),
            0x1A.toByte(),
            0x0A.toByte(),
        )
        assertThat(ProfileAvatarCodec.isValidImageBytes(png)).isTrue()
    }

    @Test
    fun `a WebP magic passes`() {
        val webp = "RIFF____WEBP".toByteArray(Charsets.US_ASCII)
        assertThat(ProfileAvatarCodec.isValidImageBytes(webp)).isTrue()
        // RIFF without WEBP is not WebP.
        val riffOnly = "RIFF____XXXX".toByteArray(Charsets.US_ASCII)
        assertThat(ProfileAvatarCodec.isValidImageBytes(riffOnly)).isFalse()
    }

    @Test
    fun `an oversize pick is refused even with a valid magic`() {
        val huge = ByteArray(ProfileAvatarCodec.MAX_PICK_BYTES + 1)
        huge[0] = 0xFF.toByte()
        huge[1] = 0xD8.toByte()
        huge[2] = 0xFF.toByte()
        assertThat(ProfileAvatarCodec.isValidImageBytes(huge)).isFalse()
    }

    @Test
    fun `the hash is 16 lowercase hex chars and deterministic`() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val hash = ProfileAvatarCodec.avatarHashHex(bytes)
        assertThat(hash).matches("[0-9a-f]{16}")
        assertThat(ProfileAvatarCodec.avatarHashHex(bytes)).isEqualTo(hash)
        assertThat(ProfileAvatarCodec.avatarHashHex(byteArrayOf(1, 2, 3, 4, 6)))
            .isNotEqualTo(hash)
    }

    @Test
    fun `normalizeDisplayName trims caps at fifty and clears blanks`() {
        assertThat(ProfileAvatarCodec.normalizeDisplayName("  Kristin  "))
            .isEqualTo("Kristin")
        assertThat(ProfileAvatarCodec.normalizeDisplayName("A".repeat(60)))
            .isEqualTo("A".repeat(50))
        assertThat(ProfileAvatarCodec.normalizeDisplayName("   ")).isNull()
        assertThat(ProfileAvatarCodec.normalizeDisplayName(null)).isNull()
    }

    @Test
    fun `decodeSampleSize downsamples a multi-megapixel pick toward the target`() {
        // 8000 px longest side, target 1024: sample 4 → ~2000 px decoded.
        assertThat(ProfileAvatarCodec.decodeSampleSize(8000, 6000, 1024)).isEqualTo(4)
        assertThat(ProfileAvatarCodec.decodeSampleSize(4032, 3024, 1024)).isEqualTo(2)
        assertThat(ProfileAvatarCodec.decodeSampleSize(2048, 2048, 1024)).isEqualTo(2)
        // Already at or under target: no sampling, never upscale.
        assertThat(ProfileAvatarCodec.decodeSampleSize(1024, 768, 1024)).isEqualTo(1)
        assertThat(ProfileAvatarCodec.decodeSampleSize(512, 512, 1024)).isEqualTo(1)
        // Undecodable bounds fall back to 1.
        assertThat(ProfileAvatarCodec.decodeSampleSize(0, 0, 1024)).isEqualTo(1)
        assertThat(ProfileAvatarCodec.decodeSampleSize(-1, 100, 1024)).isEqualTo(1)
    }

    @Test
    fun `quality ladders start at the standard quality and only step down`() {
        assertThat(ProfileAvatarCodec.STORED_QUALITY_LADDER.first())
            .isEqualTo(ProfileAvatarCodec.STORED_JPEG_QUALITY)
        assertThat(ProfileAvatarCodec.THUMBNAIL_QUALITY_LADDER.first())
            .isEqualTo(ProfileAvatarCodec.THUMBNAIL_JPEG_QUALITY)
        assertThat(ProfileAvatarCodec.STORED_QUALITY_LADDER)
            .isEqualTo(ProfileAvatarCodec.STORED_QUALITY_LADDER.sortedDescending())
        assertThat(ProfileAvatarCodec.THUMBNAIL_QUALITY_LADDER)
            .isEqualTo(ProfileAvatarCodec.THUMBNAIL_QUALITY_LADDER.sortedDescending())
    }
}
