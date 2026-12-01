/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.appearance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.InputStream

/**
 * Round 71 (item 15) — the on-disk home of per-chat background
 * images. The image lives as ONE file per conversation under
 * `filesDir/chat-backgrounds/` (`bg_<conversationId>.jpg`); the
 * Room row stores only the relative path, never the bytes.
 *
 * The file is app-private internal storage, so no permission is
 * needed to read it back. The file itself is never backed up
 * (the backup marks the path `@Transient` for the same reason),
 * but the BYTES sync since round 72: the sync layer reads them
 * back through [readBytes] and carries them as the
 * `set_chat_background` frame's `image_b64`, and stores a
 * linked device's bytes here through [saveBytes] — so the same
 * background shows on every device.
 *
 * Every BitmapFactory call is guarded end to end (`runCatching`
 * around the `Options` construction too — the constructor itself
 * throws Stub! on plain JVM): an undecodable pick fails as `null`,
 * never as a crash, and the caller shows the save-failed message.
 */
class ChatBackgroundStore(private val filesDir: File) {

    companion object {
        /** Directory under `filesDir` holding the background images. */
        const val DIR_NAME = "chat-backgrounds"

        /** Long-edge cap for a stored background: big enough for a thread, small on disk. */
        const val MAX_LONG_EDGE_PX = 1080

        /** JPEG quality for the stored copy. */
        const val JPEG_QUALITY = 85

        /** A pick bigger than this is refused rather than read into memory. */
        const val MAX_INPUT_BYTES = 20 * 1024 * 1024

        fun fileName(conversationId: Long): String = "bg_$conversationId.jpg"

        fun relativePath(conversationId: Long): String = "$DIR_NAME/${fileName(conversationId)}"
    }

    private val dir: File get() = File(filesDir, DIR_NAME)

    /**
     * Resolves a stored relative path to its file, or `null` when
     * the path is not one this store could have written. Defence in
     * depth (the same shape as the avatar-URI whitelist): only
     * `chat-backgrounds/bg_<digits>.jpg` resolves — an absolute
     * path, a `..` traversal, a `content://` URI or any other
     * directory never reaches the filesystem, so a corrupt or
     * hostile row cannot make the thread render an arbitrary file.
     */
    fun resolveFile(relativePath: String?): File? {
        if (relativePath == null) return null
        val segments = relativePath.split("/")
        if (segments.size != 2 || segments[0] != DIR_NAME) return null
        val name = segments[1]
        if (!name.matches(Regex("bg_[0-9]+\\.jpg"))) return null
        return File(dir, name)
    }

    /**
     * Downscales [input] to [MAX_LONG_EDGE_PX] on the long edge and
     * stores it as a JPEG for [conversationId], overwriting any
     * previous background for that conversation. Returns the
     * relative path to store in Room, or `null` when the image
     * cannot be read or decoded (oversized, empty, corrupt).
     */
    fun saveImage(conversationId: Long, input: InputStream): String? {
        val bytes = readCappedBytes(input) ?: return null
        val bitmap = decodeDownscaled(bytes) ?: return null
        return try {
            dir.mkdirs()
            val target = File(dir, fileName(conversationId))
            target.outputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return null
            }
            relativePath(conversationId)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    /**
     * Reads [input] with a running cap (not `readBytes()`): an
     * unbounded read would OOM on a hostile stream before any size
     * check could run. `null` when the stream errors, is empty, or
     * runs over [MAX_INPUT_BYTES].
     */
    private fun readCappedBytes(input: InputStream): ByteArray? {
        return runCatching {
            val sink = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_INPUT_BYTES) return null
                sink.write(buffer, 0, read)
            }
            sink.toByteArray().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** Decodes [bytes] downscaled to [MAX_LONG_EDGE_PX], or `null` when undecodable. */
    private fun decodeDownscaled(bytes: ByteArray): Bitmap? {
        val bounds = runCatching {
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        }.getOrNull() ?: return null
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, MAX_LONG_EDGE_PX)
        val options = runCatching {
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        }.getOrNull() ?: return null
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }.getOrNull()
    }

    /** Deletes the stored image for [conversationId], if any. `true` when a file was removed. */
    fun delete(conversationId: Long): Boolean {
        return runCatching { File(dir, fileName(conversationId)).delete() }.getOrDefault(false)
    }

    /**
     * Round 72 — stores already-downscaled JPEG [bytes] verbatim
     * for [conversationId], overwriting any previous background
     * for that conversation. The sync path uses this, not
     * [saveImage]: the bytes arrive already downscaled (the
     * sender's picker did the downscale, or the hub's own store
     * did), so no Bitmap decode runs here — and this stays safe
     * on plain JVM. Returns the relative path to store in Room,
     * or `null` when the bytes are empty, over
     * [MAX_INPUT_BYTES], or not a JPEG (the SOI marker) — a
     * corrupt or hostile frame never becomes a stored file.
     */
    fun saveBytes(conversationId: Long, bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) return null
        if (!isJpeg(bytes)) return null
        return try {
            dir.mkdirs()
            File(dir, fileName(conversationId)).writeBytes(bytes)
            relativePath(conversationId)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Round 72 — reads the stored image for a Room row back as
     * bytes, or `null` when the path is not one this store could
     * have written ([resolveFile]) or the file cannot be read.
     * The sync snapshot and the hub-local forwarder use this to
     * put the stored image on the wire.
     */
    fun readBytes(relativePath: String?): ByteArray? {
        val file = resolveFile(relativePath) ?: return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** True when [bytes] start with the JPEG SOI marker — every JPEG does. */
    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    /**
     * The downscale factor (a power of two, as `inSampleSize`
     * requires): the smallest one that brings the long edge under
     * [MAX_LONG_EDGE_PX]. A picture already small enough decodes
     * at full size (`1`).
     */
    internal fun sampleSizeFor(width: Int, height: Int, maxLongEdge: Int): Int {
        var sample = 1
        var longEdge = maxOf(width, height)
        while (longEdge / sample > maxLongEdge) sample *= 2
        return sample
    }
}
