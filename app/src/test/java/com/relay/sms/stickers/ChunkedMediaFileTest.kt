/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Completed HD group front blank/grey (Kristin 2026-12-04,
 * again 2026-12-06): a reassembled cache file was trusted on
 * "non-empty" alone, so a bad file stranded the stack front
 * across leave/re-enter. Materialization now validates the
 * photo signature and repairs from the chunks; display
 * selection falls back to the thumbnail when the full file
 * cannot decode on this phone.
 */
class ChunkedMediaFileTest {

    @TempDir
    lateinit var dir: File

    private val jpeg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00,
    )

    @Test
    fun `photo signatures are checked per extension`() {
        assertThat(chunkedPhotoBytesLookValid(jpeg, "jpg")).isTrue()
        assertThat(chunkedPhotoBytesLookValid(jpeg, "png")).isFalse()
        assertThat(
            chunkedPhotoBytesLookValid(byteArrayOf(1, 2, 3), "jpg"),
        ).isFalse()
        assertThat(chunkedPhotoBytesLookValid(ByteArray(0), "jpg")).isFalse()
        val heic = ByteArray(12).also {
            "ftyp".toByteArray().copyInto(it, 4)
            "heic".toByteArray().copyInto(it, 8)
        }
        assertThat(chunkedPhotoBytesLookValid(heic, "heic")).isTrue()
        assertThat(chunkedPhotoBytesLookValid(heic, "jpg")).isFalse()
    }

    @Test
    fun `bad cache file is repaired from reassembled bytes`() = runBlocking {
        val out = File(dir, "transfer.jpg")
        out.writeBytes(byteArrayOf(1, 2, 3))
        var reassemblies = 0
        val ok = materializeChunkedMediaFile(out, "jpg") {
            reassemblies++
            jpeg
        }
        assertThat(ok).isTrue()
        assertThat(reassemblies).isEqualTo(1)
        assertThat(out.readBytes()).isEqualTo(jpeg)
    }

    @Test
    fun `valid cache file is kept without reassembling`() = runBlocking {
        val out = File(dir, "transfer.jpg")
        out.writeBytes(jpeg)
        var reassemblies = 0
        val ok = materializeChunkedMediaFile(out, "jpg") {
            reassemblies++
            byteArrayOf(9, 9, 9)
        }
        assertThat(ok).isTrue()
        assertThat(reassemblies).isEqualTo(0)
        assertThat(out.readBytes()).isEqualTo(jpeg)
    }

    @Test
    fun `invalid reassembled bytes never land in the cache`() = runBlocking {
        val out = File(dir, "transfer.jpg")
        val ok = materializeChunkedMediaFile(out, "jpg") {
            byteArrayOf(1, 2, 3)
        }
        assertThat(ok).isFalse()
        assertThat(out.exists()).isFalse()
    }

    @Test
    fun `decodable cache key tracks size and mtime`() {
        // Thread-open lag (Kristin 2026-12-07): the decodability
        // verdict is cached process-wide, so its key must change
        // when the file is repaired/replaced and stay put while
        // the file is untouched.
        val file = File(dir, "transfer.jpg").apply { writeBytes(jpeg) }
        val key = chunkedDecodableCacheKey(file, "jpg")
        assertThat(chunkedDecodableCacheKey(file, "JPG")).isEqualTo(key)
        file.appendBytes(byteArrayOf(1))
        assertThat(chunkedDecodableCacheKey(file, "jpg")).isNotEqualTo(key)
        val resized = chunkedDecodableCacheKey(file, "jpg")
        file.setLastModified(file.lastModified() + 10_000)
        assertThat(chunkedDecodableCacheKey(file, "jpg"))
            .isNotEqualTo(resized)
    }

    @Test
    fun `cache file validity is signature for photos, non-empty otherwise`() {
        val photo = File(dir, "transfer.jpg").apply { writeBytes(jpeg) }
        val badPhoto = File(dir, "bad.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val video = File(dir, "transfer.mp4").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        assertThat(chunkedCacheFileValid(photo, "jpg")).isTrue()
        assertThat(chunkedCacheFileValid(badPhoto, "jpg")).isFalse()
        assertThat(chunkedCacheFileValid(video, "mp4")).isTrue()
        assertThat(
            chunkedCacheFileValid(File(dir, "missing.mp4"), "mp4"),
        ).isFalse()
    }

    @Test
    fun `display file prefers thumbnail over undecodable full file`() {
        // Plain JVM: BitmapFactory bounds throw, so neither file
        // "decodes" here — selection must still return an
        // existing file (tap-to-open reaches the real bytes)
        // rather than null/grey.
        val full = File(dir, "transfer.heic").apply { writeBytes(jpeg) }
        val thumb = File(dir, "transfer.thumb.jpg").apply { writeBytes(jpeg) }
        assertThat(chunkedDisplayFile(full, thumb, "heic")).isNotNull()
        assertThat(chunkedDisplayFile(null, thumb, "heic")).isEqualTo(thumb)
        assertThat(
            chunkedDisplayFile(File(dir, "missing.jpg"), null, "jpg"),
        ).isNull()
    }
}
