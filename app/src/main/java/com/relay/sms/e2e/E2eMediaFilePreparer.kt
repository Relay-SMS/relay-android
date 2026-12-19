/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.relay.sms.core.crypto.AeadCipher
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.e2e.MediaFileInput
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One prepared file: the ciphertext temp file + its key-message
 * JSON + the key itself. The JSON is sent (all files) before the
 * caller dispatches (all parts) — keys first, parts second. The
 * key rides along so the sender can RETAIN it
 * ([E2eMediaKeyStore.storeSent], round 67): a receiver whose key
 * SMS never arrived asks for this file's key by id, and the
 * answer must be this same key — re-encrypting would mint a new
 * id that does not match the part already on the receiver.
 */
data class PreparedMediaFile(val file: File, val keyPayload: ByteArray, val key: E2eMediaKeyMessage.MediaKey)

/** Parsed chunk wire name: kind:transferId identity plus position. */
data class TransferChunk(val transferId: String, val index: Int, val total: Int, val extension: String)

fun parseTransferChunk(fileName: String): TransferChunk? {
    com.relay.sms.data.stickers.parseMediaChunk(fileName)?.let {
        return TransferChunk("media:${it.transferId}", it.index, it.total, it.extension)
    }
    com.relay.sms.data.stickers.parseSingleStickerChunk(fileName)?.let {
        return TransferChunk("sticker:${it.transferId}", it.index, it.total, it.extension)
    }
    com.relay.sms.data.stickers.parseStickerPackChunk(fileName)?.let {
        return TransferChunk("pack:${it.transferId}", it.index, it.total, "zip")
    }
    return null
}

/** Master-secret context for one chunk of a transfer-envelope send. */
data class TransferContext(
    val chunk: TransferChunk,
    val master: ByteArray,
    val sendEnvelope: Boolean,
    /** Recipient-scoped stored id (scope hash + wire id). */
    val storageTransferId: String = chunk.transferId,
)

/**
 * The per-file encryption half of media sending (round 54,
 * extracted from [E2eMediaGateImpl.prepareOne] — no behaviour
 * change): one fresh random 32-byte AES-256-GCM key per file, via
 * [AeadCipher] (the notes attachment envelope — `[version:1]
 * [iv:12][ciphertext+tag]`, 29 bytes overhead), staged as a temp
 * file under the app's private cache (`cacheDir/media_encrypted/`,
 * inside the system-writeback sandbox), named
 * `relay-media-<id>.bin` with MIME `application/octet-stream` —
 * the id is the only link to the key message, so the two must
 * agree exactly. The [E2eMediaKeyMessage.MediaKey] JSON is built
 * here too (same shape for 1:1 and group sends — the receiver
 * never learns which path the key took).
 *
 * Shared by the 1:1 gate ([E2eMediaGateImpl]) and the group gate
 * ([E2eGroupSessionManager.prepareGroupMediaSend]): the pipeline
 * is MIME-agnostic (bytes in, envelope out), which is what makes
 * images, video and voice ride the same path. The caller owns the
 * temp files (deletes after dispatch; this class deletes on its
 * own failure paths) and prunes stale ones (older than 24h — a
 * process death between prepare and delete) on the next prepare.
 */
@Singleton
class E2eMediaFilePreparer @Inject constructor(
    private val cipher: AeadCipher,
    @ApplicationContext private val context: Context,
) {

    /**
     * One file's encryption + staging, as a value: the per-file
     * failure points (unreadable, empty, encrypt, stage) all
     * report a reason instead of returning early, so the callers
     * stay under the return-count limit.
     *
     * Round 69 — [caption] is the message's caption, passed only
     * for the FIRST file (a caption belongs to the message, not
     * to a file): it is encrypted with this file's fresh key
     * ([E2eMediaKeyMessage.encryptCaption]) and carried in the
     * key message, so the MMS text part can go out empty. A
     * caption-encryption failure fails the file like any other
     * encryption failure.
     */
    sealed interface PrepareOneResult {
        data class Ok(val file: PreparedMediaFile) : PrepareOneResult
        data class Failed(val reason: String) : PrepareOneResult
    }

    /** The ciphertext temp-file directory (inside the private cache sandbox). */
    fun cipherDir(): File = File(context.cacheDir, CIPHER_DIR).apply { mkdirs() }

    fun prepareOne(
        input: MediaFileInput,
        dir: File,
        caption: String? = null,
        messageId: String? = null,
        transfer: TransferContext? = null,
        compactKey: Boolean = false,
        compactBinary: Boolean = false,
    ): PrepareOneResult {
        val plaintext = runCatching { input.file.readBytes() }.getOrNull()
        return when {
            plaintext == null ->
                PrepareOneResult.Failed("could not read the attachment")
            plaintext.isEmpty() -> PrepareOneResult.Failed("attachment is empty")
            else -> {
                val transferKey = transfer?.let {
                    E2eMediaKeyMessage.TransferKey(
                        transferId = it.chunk.transferId,
                        master = it.master,
                        total = it.chunk.total,
                        mime = input.mimeType,
                        leaderName = E2eMediaKeyMessage.chunkName(
                            input.file.name,
                            1,
                            it.chunk.total,
                        ),
                        chunkBytes = com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES,
                        totalSizeBytes = transferTotalSize(it.chunk),
                        messageId = messageId,
                    )
                }
                val key = transferKey?.let {
                    E2eMediaKeyMessage.deriveChunkKey(it, transfer.chunk.index)
                } ?: E2eMediaKeyMessage.generateKey()
                // Binary v4/v5 derives the file id from the key,
                // so the id itself never rides the wire (one
                // segment without a caption/thumbnail).
                val id = transferKey?.let {
                    E2eMediaKeyMessage.derivedFileId(it, transfer.chunk.index)
                } ?: if (compactBinary) {
                    E2eMediaKeyMessage.derivedFileIdFromKey(key)
                } else {
                    E2eMediaKeyMessage.generateFileId()
                }
                val aad = transfer?.let {
                    E2eMediaKeyMessage.chunkAad(it.chunk.transferId, it.chunk.index)
                }
                when (val result = cipher.encryptRaw(key, plaintext, aad)) {
                    is Outcome.Success -> {
                        val outFile = File(dir, E2eMediaKeyMessage.partFileName(id))
                        val staged = runCatching {
                            outFile.writeBytes(result.value)
                        }.isSuccess
                        if (!staged) {
                            PrepareOneResult.Failed("could not stage the encrypted file")
                        } else {
                            // Round 69 — the caption rides the
                            // first file's key message, encrypted
                            // with this file's fresh key. A blank
                            // caption encrypts to nothing (no `cap`
                            // field — the receiver falls back to
                            // the plain text part, which is empty
                            // anyway); a non-blank caption that
                            // fails to encrypt fails the file.
                            val leaderKey = transferKey?.let {
                                E2eMediaKeyMessage.deriveChunkKey(it, 1)
                            } ?: key
                            val leaderId = transferKey?.let {
                                E2eMediaKeyMessage.derivedFileId(it, 1)
                            } ?: id
                            val captionB64 = if (caption.isNullOrBlank()) {
                                null
                            } else {
                                E2eMediaKeyMessage.encryptCaption(
                                    cipher,
                                    leaderKey,
                                    leaderId,
                                    caption,
                                ) ?: return PrepareOneResult.Failed("caption encryption failed")
                            }
                            // Tiny blurry preview on the HD leader
                            // chunk's key: the receiver shows it at
                            // 50% under centered progress instead of
                            // the grey Receiving card. Best-effort:
                            // no preview file / decode failure just
                            // omits the field (old behavior).
                            val thumbB64 = chunkLeaderThumbJpeg(input.file.name, plaintext)
                                ?.let { thumb ->
                                    E2eMediaKeyMessage.encryptThumb(
                                        cipher,
                                        leaderKey,
                                        leaderId,
                                        thumb,
                                    )
                                }
                            val mediaKey = E2eMediaKeyMessage.MediaKey(
                                id = id,
                                key = key,
                                mime = input.mimeType,
                                sizeBytes = plaintext.size.toLong(),
                                sha256Hex = if (transfer != null) {
                                    E2eMediaKeyMessage.TRANSFER_SHA256
                                } else {
                                    sha256Hex(plaintext)
                                },
                                fileName = input.file.name,
                                captionB64 = captionB64,
                                thumbB64 = thumbB64,
                                messageId = messageId,
                                transferId = transfer?.storageTransferId,
                                chunkIndex = transfer?.chunk?.index,
                                chunkTotal = transfer?.chunk?.total,
                                transferMaster = transfer?.master,
                            )
                            val keyPayload = when {
                                transfer == null && compactBinary ->
                                    E2eMediaKeyMessage.encodeBinary(mediaKey)
                                        ?: E2eMediaKeyMessage.encodeCompact(mediaKey)
                                            .toByteArray(Charsets.UTF_8)
                                transfer == null && compactKey ->
                                    E2eMediaKeyMessage.encodeCompact(mediaKey)
                                        .toByteArray(Charsets.UTF_8)
                                transfer == null ->
                                    E2eMediaKeyMessage.encode(mediaKey)
                                        .toByteArray(Charsets.UTF_8)
                                !transfer.sendEnvelope -> ByteArray(0)
                                compactBinary -> E2eMediaKeyMessage.encodeTransferBinary(
                                    transferKey!!.copyWith(captionB64, thumbB64),
                                ) ?: E2eMediaKeyMessage.encodeTransfer(
                                    transferKey.copyWith(captionB64, thumbB64),
                                ).toByteArray(Charsets.UTF_8)
                                else -> E2eMediaKeyMessage.encodeTransfer(
                                    transferKey!!.copyWith(captionB64, thumbB64),
                                ).toByteArray(Charsets.UTF_8)
                            }
                            PrepareOneResult.Ok(PreparedMediaFile(outFile, keyPayload, mediaKey))
                        }
                    }
                    is Outcome.Failure -> PrepareOneResult.Failed("encryption failed")
                }
            }
        }
    }

    private fun transferTotalSize(chunk: TransferChunk): Long? {
        val tid = chunk.transferId.substringAfter(':')
        return listOf(
            File(context.filesDir, "chunked_retained/$tid.${chunk.extension}"),
            File(context.cacheDir, "chunked_media/$tid.${chunk.extension}"),
        ).firstOrNull { it.isFile && it.length() > 0L }?.length()
    }

    /** Deletes staged temp files (best-effort — delete on an already-deleted file is a no-op). */
    fun deleteAll(prepared: List<PreparedMediaFile>) {
        for (item in prepared) runCatching { item.file.delete() }
    }

    /**
     * Best-effort prune of ciphertext temp files older than 24h —
     * the only leak path is a process death between prepare and
     * the caller's post-dispatch delete. Fresh files (an in-flight
     * send's parts) are never touched.
     */
    fun pruneStaleCiphertext() {
        runCatching {
            val dir = File(context.cacheDir, CIPHER_DIR)
            val cutoff = System.currentTimeMillis() - STALE_CIPHER_MS
            dir.listFiles()
                ?.filter { it.isFile && it.lastModified() < cutoff }
                ?.forEach { runCatching { it.delete() } }
        }
    }

    /**
     * Tiny preview JPEG for an HD media chunk leader. Sources,
     * in order: the sender preview copy
     * (`chunked_media/<tid>.<ext>`, written before chunk 1 sends
     * on the phone), the retained source
     * (`chunked_retained/<tid>.<ext>`, survives a cache clear),
     * an already-materialized `<tid>.thumb.jpg`, and finally a
     * partial decode of the leader chunk's own bytes — the
     * linked-device send path, where the hub only ever sees one
     * chunk at a time and no preview copy exists on it. A
     * truncated JPEG/WebP/GIF still decodes its top rows, which
     * at 48px is a usable blurry preview; video has no partial
     * fallback. Null for non-leader / non-media chunks and any
     * decode failure. Longest side 48px, quality stepped down
     * until under the wire cap. The image decode is sampled:
     * decoding a full HD photo just to shrink it to 48px could
     * OOM and silently drop the preview (grey card for the
     * whole transfer, Kristin 2026-12-06).
     */
    private fun chunkLeaderThumbJpeg(
        chunkFileName: String,
        leaderChunkBytes: ByteArray,
    ): ByteArray? =
        runCatching {
            val chunk = com.relay.sms.data.stickers.parseMediaChunk(chunkFileName)
                ?: return@runCatching null
            if (chunk.index != 1) return@runCatching null
            val source = listOf(
                File(
                    context.cacheDir,
                    "chunked_media/${chunk.transferId}.${chunk.extension}",
                ),
                File(
                    context.filesDir,
                    "chunked_retained/${chunk.transferId}.${chunk.extension}",
                ),
            ).firstOrNull { it.exists() && it.length() > 0L }
            if (source == null) {
                val existingThumb = File(
                    context.cacheDir,
                    "chunked_media/${chunk.transferId}.thumb.jpg",
                ).takeIf { it.exists() && it.length() in 1..E2eMediaKeyMessage.MAX_THUMB_BYTES.toLong() }
                if (existingThumb != null) return@runCatching existingThumb.readBytes()
                if (chunk.isVideo) return@runCatching null
            }
            val bitmap = when {
                chunk.isVideo -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(source!!.absolutePath)
                        retriever.getFrameAtTime(0)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
                source != null -> decodeSampled(source)
                else -> decodeSampled(leaderChunkBytes)
            } ?: return@runCatching null
            val scale = THUMB_MAX_SIDE_PX.toFloat() /
                maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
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
            bytes.takeIf { it.size <= E2eMediaKeyMessage.MAX_THUMB_BYTES }
        }.getOrNull()

    /** Sampled decode of an image file toward [THUMB_MAX_SIDE_PX]; null on failure. */
    private fun decodeSampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = thumbSampleSize(bounds.outWidth, bounds.outHeight)
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    /** Sampled decode of (possibly truncated) image bytes; null on failure. */
    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = thumbSampleSize(bounds.outWidth, bounds.outHeight)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        /** Ciphertext temp files live here (inside the private cache sandbox). */
        const val CIPHER_DIR = "media_encrypted"

        /** A ciphertext temp file older than this is a leaked one (pruned on prepare). */
        const val STALE_CIPHER_MS = 24 * 60 * 60 * 1000L

        /** Longest side of the tiny HD leader preview, in pixels. */
        const val THUMB_MAX_SIDE_PX = 48
    }
}

/**
 * Power-of-two decode sample that brings the longest side to
 * at most twice [E2eMediaFilePreparer.THUMB_MAX_SIDE_PX] (the
 * exact scale-down happens on the sampled bitmap). Unknown
 * bounds (a truncated header) sample by 8 — still far cheaper
 * than a full decode, and the partial rows that do decode are
 * the preview.
 */
internal fun thumbSampleSize(width: Int, height: Int): Int {
    val longest = maxOf(width, height)
    if (longest <= 0) return 8
    var sample = 1
    while (longest / (sample * 2) >= E2eMediaFilePreparer.THUMB_MAX_SIDE_PX) {
        sample *= 2
    }
    return sample
}
