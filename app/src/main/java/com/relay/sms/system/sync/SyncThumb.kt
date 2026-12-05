/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.domain.model.Attachment
import com.relay.sms.e2e.E2eMediaKeyMessage
import java.io.ByteArrayOutputStream
import java.io.File

/** Tiny preview JPEG (<=2 KB) for linked-device receiving/downloading cards. */
internal fun syncThumbBase64(
    context: Context,
    attachment: Attachment,
    keyThumb: ByteArray?,
): String? = runCatching {
    val chunk = attachment.fileName?.let(::parseMediaChunk)
    val bytes = when {
        chunk != null -> {
            if (chunk.index != 1) return@runCatching null
            keyThumb?.takeIf(::isSyncThumb)
                ?: File(context.cacheDir, "chunked_media/${chunk.transferId}.thumb.jpg")
                    .takeIf { it.isFile }
                    ?.readBytes()
                    ?.takeIf(::isSyncThumb)
                ?: deriveThumb(
                    File(
                        context.cacheDir,
                        "chunked_media/${chunk.transferId}.${chunk.extension}",
                    ),
                    chunk.isVideo,
                )
        }
        attachment.mimeType.startsWith("video/", ignoreCase = true) ->
            ordinaryVideoThumb(context, attachment)
        else -> null
    } ?: return@runCatching null
    Base64.encodeToString(bytes, Base64.NO_WRAP)
}.getOrNull()

private fun isSyncThumb(bytes: ByteArray): Boolean =
    bytes.size in 1..E2eMediaKeyMessage.MAX_THUMB_BYTES &&
        bytes.size > 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte()

private fun ordinaryVideoThumb(context: Context, attachment: Attachment): ByteArray? {
    val dir = File(context.cacheDir, "sync_thumbs").apply { mkdirs() }
    val cached = File(dir, "${attachment.id}.jpg")
    if (cached.isFile) return cached.readBytes().takeIf(::isSyncThumb)
    val miss = File(dir, "${attachment.id}.miss")
    if (miss.isFile) return null
    val bytes = deriveThumb(context, attachment.localUri)
    if (bytes == null) {
        runCatching { miss.writeBytes(byteArrayOf(1)) }
        return null
    }
    runCatching {
        val tmp = File(dir, "${attachment.id}.jpg.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(cached)) {
            tmp.copyTo(cached, overwrite = true)
            tmp.delete()
        }
    }
    return bytes
}

private fun deriveThumb(file: File, isVideo: Boolean): ByteArray? {
    if (!file.isFile || file.length() == 0L) return null
    val bitmap = if (isVideo) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0)
        } finally {
            runCatching { retriever.release() }
        }
    } else {
        BitmapFactory.decodeFile(file.absolutePath)
    } ?: return null
    return encodeThumb(bitmap)
}

private fun deriveThumb(context: Context, localUri: String): ByteArray? {
    if (localUri.isBlank()) return null
    val retriever = MediaMetadataRetriever()
    val bitmap = try {
        if (localUri.startsWith("content://") || localUri.startsWith("file://")) {
            retriever.setDataSource(context, Uri.parse(localUri))
        } else {
            retriever.setDataSource(localUri)
        }
        retriever.getFrameAtTime(100_000)
            ?: retriever.getFrameAtTime(0)
    } finally {
        runCatching { retriever.release() }
    } ?: return null
    return encodeThumb(bitmap)
}

private fun encodeThumb(bitmap: Bitmap): ByteArray? {
    val scale = 48f / maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
    val scaled = if (scale < 1f) {
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bitmap
    }
    var quality = 45
    var bytes: ByteArray
    do {
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bytes = out.toByteArray()
        quality -= 15
    } while (bytes.size > E2eMediaKeyMessage.MAX_THUMB_BYTES && quality > 0)
    return bytes.takeIf(::isSyncThumb)
}
