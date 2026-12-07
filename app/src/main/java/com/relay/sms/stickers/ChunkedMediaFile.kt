/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.graphics.BitmapFactory
import java.io.File

private val CHUNKED_PHOTO_EXTENSIONS =
    setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif")

/**
 * Whether [bytes] carry the signature of a photo in [extension]
 * format. A reassembled cache file used to be trusted on
 * "non-empty" alone, so one bad write (or bytes that never were
 * the photo) stranded the grouped stack's front card grey
 * forever — leaving and re-entering changed nothing, because
 * every layer kept re-trusting the same file (Kristin
 * 2026-12-06, partner's 2-photo HD stack: front blank, peek
 * fine). Signature first; decodability is
 * [chunkedMediaFileDecodable].
 */
internal fun chunkedPhotoBytesLookValid(
    bytes: ByteArray,
    extension: String,
): Boolean {
    fun startsWith(vararg prefix: Int): Boolean =
        bytes.size >= prefix.size &&
            prefix.indices.all { bytes[it] == prefix[it].toByte() }

    fun asciiAt(offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length &&
            text.indices.all { bytes[offset + it] == text[it].code.toByte() }

    return when (extension.lowercase()) {
        "jpg", "jpeg" -> startsWith(0xFF, 0xD8, 0xFF)
        "png" -> startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        "gif" -> asciiAt(0, "GIF8")
        "webp" -> asciiAt(0, "RIFF") && asciiAt(8, "WEBP")
        // ISO-BMFF: size(4) + "ftyp" + a HEIF-family brand.
        "heic", "heif" -> asciiAt(4, "ftyp") &&
            listOf("heic", "heix", "hevc", "heim", "heis", "mif1", "mif2", "msf1")
                .any { asciiAt(8, it) }
        else -> bytes.isNotEmpty()
    }
}

/** Header-only twin of [chunkedPhotoBytesLookValid] for a file. */
internal fun chunkedPhotoFileLooksValid(file: File, extension: String): Boolean {
    if (!file.exists() || file.length() == 0L) return false
    val header = runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(16)
            var read = 0
            while (read < buffer.size) {
                val count = input.read(buffer, read, buffer.size - read)
                if (count < 0) break
                read += count
            }
            buffer.copyOf(read)
        }
    }.getOrNull() ?: return false
    return chunkedPhotoBytesLookValid(header, extension)
}

/**
 * Whether this device can actually decode the photo file.
 * Signature-valid is not enough: an HEIC reassembled on a phone
 * without a HEIF decoder (or a truncated JPEG) passes the
 * signature and still renders Coil's grey error tile. Bounds
 * decode only; guarded end to end because
 * `BitmapFactory.Options()` itself throws on plain JVM.
 */
internal fun chunkedMediaFileDecodable(file: File, extension: String): Boolean {
    val ext = extension.lowercase()
    if (ext !in CHUNKED_PHOTO_EXTENSIONS) {
        return file.exists() && file.length() > 0L
    }
    // This runs in composition (grouped-stack front selection,
    // bubble first paint) for every HD photo anchor in the
    // window, on every messages emission — an open + header
    // read + bounds decode per photo per emission made opening
    // an E2E HD thread stutter (Kristin 2026-12-07). A
    // reassembled cache file is immutable once written, so the
    // verdict is cached process-wide keyed by path + size +
    // mtime: a repaired/replaced file changes the key and is
    // re-checked, an unchanged one never re-opens.
    val key = chunkedDecodableCacheKey(file, ext)
    synchronized(chunkedDecodableCache) {
        chunkedDecodableCache[key]?.let { return it }
    }
    val decodable = chunkedPhotoFileLooksValid(file, ext) && runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        bounds.outWidth > 0 && bounds.outHeight > 0
    }.getOrDefault(false)
    synchronized(chunkedDecodableCache) {
        chunkedDecodableCache[key] = decodable
        while (chunkedDecodableCache.size > CHUNKED_DECODABLE_CACHE_MAX) {
            chunkedDecodableCache.remove(chunkedDecodableCache.keys.first())
        }
    }
    return decodable
}

/** Cache identity for [chunkedMediaFileDecodable]; pure. */
internal fun chunkedDecodableCacheKey(file: File, extension: String): String =
    "${file.absolutePath}|${extension.lowercase()}|" +
        "${file.length()}|${file.lastModified()}"

private const val CHUNKED_DECODABLE_CACHE_MAX = 256

/** Bounded verdict cache; access-ordered so eviction is LRU. */
private val chunkedDecodableCache =
    LinkedHashMap<String, Boolean>(64, 0.75f, true)

/**
 * Whether the reassembled cache [file] already holds usable
 * bytes for [extension]: signature-valid for a photo, merely
 * non-empty otherwise. The thread-open materialization pass
 * uses it to tell a file that was already there (no UI state
 * change needed) from one that just landed.
 */
internal fun chunkedCacheFileValid(file: File, extension: String): Boolean {
    val ext = extension.lowercase()
    return if (ext in CHUNKED_PHOTO_EXTENSIONS) {
        chunkedPhotoFileLooksValid(file, ext)
    } else {
        file.exists() && file.length() > 0L
    }
}

/**
 * The file a completed HD photo surface should display: the
 * reassembled photo itself when it decodes here, else the
 * sender thumbnail (full opacity, still clickable — never a
 * grey tile over a photo that exists), else whatever exists so
 * tap-to-open/save still reach the real bytes.
 */
internal fun chunkedDisplayFile(
    full: File?,
    thumb: File?,
    extension: String,
): File? {
    if (full != null && chunkedMediaFileDecodable(full, extension)) return full
    if (thumb != null && chunkedMediaFileDecodable(thumb, "jpg")) return thumb
    return full?.takeIf { it.exists() && it.length() > 0L }
        ?: thumb?.takeIf { it.exists() && it.length() > 0L }
}

/**
 * Writes [bytes] to [out] atomically (unique temp file + rename),
 * never replacing a file that is already there. A transfer's
 * reassembled/preview file is immutable once written, and an
 * external viewer (Google Photos) may be reading it: replacing
 * or truncating it underneath the viewer makes the displayed
 * image flash/reload (Kristin 2026-12-05 — first open flashed,
 * repeat open did not). Concurrent writers (bubble, stack,
 * gallery) also raced on one shared `.tmp` name and the loser
 * fell back to an in-place overwrite; a unique temp name plus
 * keep-existing removes both churn paths.
 */
internal fun writeChunkedMediaAtomically(out: File, bytes: ByteArray) {
    if (out.exists() && out.length() > 0L) return
    val tmp = File(
        out.parentFile,
        "${out.name}.${java.util.UUID.randomUUID()}.tmp",
    )
    try {
        tmp.outputStream().use { it.write(bytes) }
        if (out.exists() && out.length() > 0L) return
        if (!tmp.renameTo(out) && !out.exists()) {
            tmp.copyTo(out, overwrite = false)
        }
    } finally {
        runCatching { tmp.delete() }
    }
}

/**
 * Materializes a completed transfer's cache file, repairing a
 * bad one: an existing file whose signature does not match its
 * extension is replaced by the freshly reassembled bytes
 * (atomically, via unique temp + rename) instead of being
 * trusted forever. A signature-valid file is kept untouched —
 * it may be an HEIC this phone cannot decode but an external
 * viewer can, and replacing it under that viewer is the flash
 * [writeChunkedMediaAtomically] exists to prevent; display
 * surfaces fall back to the thumbnail for those.
 *
 * Returns true when [out] holds signature-valid bytes after.
 */
internal suspend fun materializeChunkedMediaFile(
    out: File,
    extension: String,
    reassemble: suspend () -> ByteArray?,
): Boolean {
    val ext = extension.lowercase()
    val isPhoto = ext in CHUNKED_PHOTO_EXTENSIONS
    fun cacheValid(): Boolean = chunkedCacheFileValid(out, ext)
    if (cacheValid()) return true
    val bytes = reassemble()?.takeIf {
        !isPhoto || chunkedPhotoBytesLookValid(it, ext)
    } ?: return false
    out.parentFile?.mkdirs()
    val tmp = File(
        out.parentFile,
        "${out.name}.${java.util.UUID.randomUUID()}.tmp",
    )
    return try {
        tmp.outputStream().use { it.write(bytes) }
        // Another writer may have landed a valid file meanwhile.
        if (!cacheValid()) {
            check(!out.exists() || out.delete())
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = false)
            }
        }
        cacheValid()
    } catch (_: Exception) {
        false
    } finally {
        runCatching { tmp.delete() }
    }
}
