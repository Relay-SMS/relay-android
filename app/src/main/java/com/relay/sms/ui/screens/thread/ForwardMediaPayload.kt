/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.data.stickers.parseSingleStickerChunk
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.stickers.materializeChunkedMediaFile
import com.relay.sms.stickers.reassembleChunkAttachments
import com.relay.sms.stickers.writeChunkedMediaAtomically
import java.io.File

/** One forwardable media payload: a readable URI plus its real MIME type. */
internal data class ForwardMediaPayload(
    val uri: Uri,
    val mimeType: String,
)

/** MIME type for a reassembled chunk extension; never octet-stream for media. */
internal fun forwardMimeTypeForExtension(extension: String): String =
    when (extension.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "mkv" -> "video/x-matroska"
        "tgs" -> "application/x-tgsticker"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

/** Extension carried by a chunk wire name (`zip` for a sticker pack). */
internal fun forwardChunkExtension(effectiveFileName: String?): String? =
    parseMediaChunk(effectiveFileName)?.extension
        ?: parseSingleStickerChunk(effectiveFileName)?.extension
        ?: parseChunkTransfer(effectiveFileName)?.let { "zip" }

/**
 * Resolves what forwarding [attachment] may stage.
 *
 * A chunk row's attachment is ONE wire part (`relay-media-…mp4.part`,
 * octet-stream, ~225 kB): staging it forwards a blue file card, not
 * the video (Kristin 2026-12-10). Chunked media/stickers/packs
 * therefore stage the reassembled cache file, reassembling from the
 * thread's chunk rows first when the cache file is not there yet.
 * An ordinary encrypted part stages its decrypted plaintext under
 * the key's real name/MIME. Anything unreadable stages nothing —
 * never a chunk part and never ciphertext.
 */
internal suspend fun resolveForwardMedia(
    context: Context,
    attachment: Attachment,
    threadMessages: List<Message>,
    resolver: E2eMediaResolver?,
): ForwardMediaPayload? {
    val key = resolver?.let { runCatching { it.keyFor(attachment) }.getOrNull() }
    val effectiveName = key?.fileName ?: attachment.fileName
    val chunk = parseChunkTransfer(effectiveName)
    return when {
        chunk != null -> chunkForwardPayload(
            context = context,
            chunk = chunk,
            effectiveName = effectiveName,
            threadMessages = threadMessages,
            resolver = resolver,
        )
        key != null && resolver != null -> decryptedForwardPayload(
            context = context,
            attachment = attachment,
            effectiveName = effectiveName,
            keyMime = key.mime,
            resolver = resolver,
        )
        // Encrypted part with no key/resolver: ciphertext
        // must never stage.
        RelayMediaFilename.isEncryptedPart(
            attachment.mimeType,
            attachment.fileName,
        ) -> null
        else -> plainForwardPayload(context, attachment)
    }
}

/** Chunked forward: the reassembled file only, never one part. */
private suspend fun chunkForwardPayload(
    context: Context,
    chunk: com.relay.sms.data.stickers.ChunkTransferRef,
    effectiveName: String?,
    threadMessages: List<Message>,
    resolver: E2eMediaResolver?,
): ForwardMediaPayload? {
    val extension = forwardChunkExtension(effectiveName)
    val file = extension?.let {
        reassembledForwardFile(
            context = context,
            transferId = chunk.transferId,
            kindKey = chunk.kindKey,
            total = chunk.total,
            extension = it,
            threadMessages = threadMessages,
            resolver = resolver,
        )
    }
    val uri = file?.let { forwardUriForFile(context, it) }
    return if (extension != null && uri != null) {
        ForwardMediaPayload(uri, forwardMimeTypeForExtension(extension))
    } else {
        null
    }
}

/** Ordinary encrypted forward: decrypted plaintext, real name/MIME. */
private suspend fun decryptedForwardPayload(
    context: Context,
    attachment: Attachment,
    effectiveName: String?,
    keyMime: String,
    resolver: E2eMediaResolver,
): ForwardMediaPayload? {
    val decrypted = resolver.decryptToPlaybackFile(attachment)
    val named = if (decrypted is Outcome.Success) {
        namedForwardCopy(context, decrypted.value, effectiveName, keyMime)
    } else {
        null
    }
    val uri = named?.let { forwardUriForFile(context, it) }
    return uri?.let { ForwardMediaPayload(it, keyMime) }
}

/** Plain forward: the stored file, MIME recovered from its name. */
private fun plainForwardPayload(
    context: Context,
    attachment: Attachment,
): ForwardMediaPayload? {
    val mime = if (
        attachment.mimeType.equals("application/octet-stream", ignoreCase = true)
    ) {
        val extension = attachment.fileName
            ?.substringAfterLast('.', "")
            ?.lowercase()
            .orEmpty()
        forwardMimeTypeForExtension(extension)
    } else {
        attachment.mimeType
    }
    return existingAttachmentUri(context, attachment)
        ?.let { ForwardMediaPayload(it, mime) }
}

private suspend fun reassembledForwardFile(
    context: Context,
    transferId: String,
    kindKey: String,
    total: Int,
    extension: String,
    threadMessages: List<Message>,
    resolver: E2eMediaResolver?,
): File? {
    val dir = File(context.cacheDir, "chunked_media").apply { mkdirs() }
    val out = File(dir, "$transferId.$extension")
    if (out.isFile && out.length() > 0L) return out
    val parts = sortedMapOf<Int, Attachment>()
    for (message in threadMessages) {
        val candidate = message.attachments.singleOrNull()
        if (candidate != null) {
            val candidateKey = resolver?.let {
                runCatching { it.keyFor(candidate) }.getOrNull()
            }
            val candidateName = candidateKey?.fileName ?: candidate.fileName
            val ref = parseChunkTransfer(candidateName)
            if (ref != null &&
                ref.transferId == transferId &&
                ref.kindKey == kindKey
            ) {
                parts[ref.index] = candidate
            }
        }
    }
    if (parts.keys != (1..total).toSet()) return null
    val ordered = (1..total).map { parts.getValue(it) }
    val materialized = if (parseMediaChunk("relay-media-$transferId-1-of-2.$extension.part") != null) {
        materializeChunkedMediaFile(out, extension) {
            reassembleChunkAttachments(context, resolver, ordered)
        }
    } else {
        val bytes = reassembleChunkAttachments(context, resolver, ordered)
            ?: return null
        runCatching { writeChunkedMediaAtomically(out, bytes) }.isSuccess
    }
    return out.takeIf { materialized && it.isFile && it.length() > 0L }
}

/** Plaintext copy under the original name so staging keeps name + extension. */
private fun namedForwardCopy(
    context: Context,
    decrypted: File,
    effectiveName: String?,
    mimeType: String,
): File? {
    val safeName = effectiveName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.takeIf { it.isNotBlank() && it.contains('.') }
        ?: "relay-media.${extensionForMime(mimeType)}"
    val dir = File(context.cacheDir, "forward_media").apply { mkdirs() }
    val out = File(dir, safeName)
    return runCatching {
        decrypted.copyTo(out, overwrite = true)
        out.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()
}

private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
    "video/mp4" -> "mp4"
    "video/quicktime" -> "mov"
    "video/webm" -> "webm"
    "video/3gpp" -> "3gp"
    "video/x-matroska" -> "mkv"
    "image/jpeg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    else -> "bin"
}

private fun existingAttachmentUri(context: Context, attachment: Attachment): Uri? {
    if (attachment.localUri.isBlank()) return null
    if (attachment.localUri.startsWith("content://")) {
        return Uri.parse(attachment.localUri)
    }
    val file = File(attachment.localUri)
    return if (file.exists()) forwardUriForFile(context, file) else null
}

private fun forwardUriForFile(context: Context, file: File): Uri? =
    runCatching {
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
    }.getOrNull()
