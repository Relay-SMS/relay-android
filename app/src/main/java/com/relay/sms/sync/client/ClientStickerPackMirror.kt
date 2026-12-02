/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sticker Round B — the linked tablet's sticker-pack mirror:
 * the hub phone's `sticker_packs` snapshot merges into the
 * tablet's own pack store (PHONE packs, through
 * [StickerPackRepository.applyPhoneSyncedPacks] — the same
 * merge rules as the desktop: tombstones for local removals,
 * locally imported packs never touched, a phone pack absent
 * from the snapshot leaves), the files the tablet is missing
 * are requested one by one, and the answering
 * `sticker_pack_file_chunk` frames assemble here — offset
 * order checked, size + SHA-256 verified on the final chunk —
 * before the bytes enter the store. A gap or a mismatch
 * discards the assembly; the next snapshot re-requests
 * whatever is still missing.
 *
 * The tablet never uploads packs to the hub in this round (no
 * client→hub pack protocol): a pack installed on the tablet
 * stays the tablet's, and removing a PHONE pack here is
 * local-only.
 */
@Singleton
class ClientStickerPackMirror @Inject constructor(
    private val stickerPackRepository: StickerPackRepository,
) {

    /** In-flight pack-file assemblies by `<packId>/<file>`. */
    private val chunkBuffers = mutableMapOf<String, MutableList<ByteArray>>()

    /**
     * One `sticker_packs` snapshot: merge the metadata, then
     * request every file the store still needs through [send]
     * (the channel send — false when the session dropped; the
     * next snapshot re-requests). A failed merge drops the
     * snapshot silently — the next one reconciles.
     */
    suspend fun onStickerPacks(
        value: SyncProtocol.StickerPacks,
        send: suspend (String) -> Boolean,
    ) {
        val missing = try {
            stickerPackRepository.applyPhoneSyncedPacks(value.packs.map { it.toDomain() })
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: pack snapshot merge failed")
            return
        }
        for (ref in missing) {
            val frame = ClientFrames.encodeStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = ref.packId, file = ref.file),
            )
            if (!send(frame)) return
        }
    }

    /**
     * One `sticker_pack_file_chunk`: append in offset order,
     * verify size + SHA-256 on the final chunk, then store
     * the file. Anything out of order, oversized, or
     * mismatched discards the assembly silently.
     */
    suspend fun onStickerPackFileChunk(value: SyncProtocol.StickerPackFileChunk) {
        val key = "${value.packId}/${value.file}"
        var parts = chunkBuffers[key]
        if (value.offset == 0L || parts == null) {
            parts = mutableListOf()
            chunkBuffers[key] = parts
        }
        val received = parts.sumOf { it.size }
        if (value.offset != received.toLong()) {
            chunkBuffers.remove(key)
            return
        }
        val data = Base64Url.decode(value.dataBase64Url)
        if (data == null || received + data.size > SyncProtocol.MAX_STICKER_PACK_FILE_BYTES) {
            chunkBuffers.remove(key)
            return
        }
        parts.add(data)
        if (!value.isFinal) return
        chunkBuffers.remove(key)
        val bytes = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (part in parts) {
            part.copyInto(bytes, at)
            at += part.size
        }
        val sizeMismatch = value.sizeBytes != null && value.sizeBytes != bytes.size.toLong()
        val hashMismatch = value.sha256 != null && sha256Hex(bytes) != value.sha256.lowercase()
        if (sizeMismatch || hashMismatch) return
        try {
            stickerPackRepository.storeSyncedStickerFile(value.packId, value.file, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: pack file store failed")
        }
    }

    /**
     * One `sticker_pack_file_error`: drop any partial assembly
     * for the file. The sticker keeps its placeholder; the
     * next snapshot re-requests it.
     */
    fun onStickerPackFileError(value: SyncProtocol.StickerPackFileError) {
        chunkBuffers.remove("${value.packId}/${value.file}")
    }

    private fun SyncProtocol.SyncedStickerPack.toDomain(): SyncedStickerPack = SyncedStickerPack(
        id = id,
        title = title,
        author = author,
        coverFile = coverFile,
        createdAt = createdAt,
        items = stickers.map { item ->
            SyncedStickerPackItem(
                file = item.file,
                emoji = item.emoji,
                sizeBytes = item.sizeBytes,
                sha256 = item.sha256,
            )
        },
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
