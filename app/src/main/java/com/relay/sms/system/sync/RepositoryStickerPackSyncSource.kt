/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackUploadStatus
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import com.relay.sms.stickers.BuiltinStickerPackStore
import com.relay.sms.sync.AttachmentData
import com.relay.sms.sync.AttachmentOpenResult
import com.relay.sms.sync.StickerPackSyncSource
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.ui.components.PickerRecentsStore
import com.relay.sms.ui.components.StickerRecent
import com.relay.sms.ui.components.StickerRecentsState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sticker Round B glue (SYNC_PROTOCOL.md, Sticker pack sync):
 * the [StickerPackSyncSource] implementation — the one place
 * that knows both the sync wire DTOs and the pack store, so
 * the sync package itself keeps importing no app code. Same
 * shape as the note / E2E glue next to it.
 *
 * The snapshot reads the installed packs through
 * [StickerPackRepository.observeAll] (the picker's own order:
 * alphabetical by title) and stats + hashes each sticker file
 * in `filesDir/sticker_packs/<id>/`. Hashing is cached by
 * (path, length, last-modified): a pack file never changes in
 * place (install writes it once, removal deletes the dir), so
 * repeat snapshots — every reconnect, every live change —
 * re-hash nothing that did not change.
 *
 * Every installed pack syncs, whatever its source: a pack this
 * device itself mirrored from a hub while it was a linked
 * tablet is a real pack on this device, and serving it onward
 * when this device is the hub is the honest set. Hub-side
 * upload acceptance is likewise ungated: the announcement
 * carries no install origin, creation was gated on the
 * device that made/imported the pack, and refusing here
 * would strand Free Signal/Telegram/received packs and
 * existing packs after a Pro lapse. The snapshot
 * carries the display order ([StickerPackRepository
 * .observeAll]'s order) so a reorder on any device lands on
 * every device. Tablet pack upload is the reverse glue: an
 * announced pack is planned/installed through the repository
 * and rename / remove / reorder write-backs apply there —
 * the collector then re-broadcasts the new set to every
 * session.
 */
@Singleton
class RepositoryStickerPackSyncSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val stickerPackRepository: StickerPackRepository,
    private val builtinStore: BuiltinStickerPackStore,
    private val pickerRecentsStore: PickerRecentsStore,
) : StickerPackSyncSource {

    /** SHA-256 cache keyed by path; the value pins the length + mtime it was computed for. */
    private val hashCache = ConcurrentHashMap<String, CachedHash>()

    override suspend fun stickerPacks(): SyncProtocol.StickerPacks =
        toWire(stickerPackRepository.observeAll().first())

    override fun observeStickerPacks(): Flow<SyncProtocol.StickerPacks> =
        // Relay Mix's spot is part of the order: a drag on
        // the phone re-broadcasts even though no pack row
        // changed.
        combine(
            stickerPackRepository.observeAll(),
            builtinStore.position,
        ) { packs, _ -> toWire(packs) }

    override suspend fun openStickerPackFile(
        packId: String,
        file: String,
    ): AttachmentOpenResult {
        // The membership guard is the pack's own item list: an
        // unsafe name, an unknown pack, and a file the pack
        // does not list all answer Unknown, so pack contents
        // can't be probed beyond the snapshot.
        if (!SyncProtocol.isSafePackComponent(packId) || !SyncProtocol.isSafePackComponent(file)) {
            return AttachmentOpenResult.Unknown
        }
        val pack = stickerPackRepository.findById(packId)
            ?.takeIf { candidate -> candidate.items.any { it.file == file } }
            ?: return AttachmentOpenResult.Unknown
        return withContext(Dispatchers.IO) {
            try {
                val stickerFile = StickerPackFiles.stickerFile(context, pack.id, file)
                if (!stickerFile.isFile || stickerFile.length() == 0L) {
                    AttachmentOpenResult.Unreadable
                } else {
                    AttachmentOpenResult.Opened(
                        AttachmentData(stickerFile.length(), stickerFile.inputStream()),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "RepositoryStickerPackSyncSource: pack file unreadable")
                AttachmentOpenResult.Unreadable
            }
        }
    }

    /**
     * Domain packs → the wire snapshot. A sticker whose file
     * no longer reads is left out (advertising it would make
     * the receiver re-request a file the hub cannot serve on
     * every snapshot), the cover falls back to the first
     * readable sticker, and a pack left with none is left out
     * entirely.
     */
    private suspend fun toWire(packs: List<StickerPack>): SyncProtocol.StickerPacks =
        withContext(Dispatchers.IO) {
            val wirePacks = packs.mapNotNull { pack -> pack.toWire() }
            SyncProtocol.StickerPacks(
                packs = wirePacks,
                order = wirePacks.map { it.id },
                activePackIds = packs.filter { it.active }.map { it.id },
                builtinAfterPackId = builtinStore.position.value,
            )
        }

    override suspend fun planStickerPackUpload(
        pack: SyncProtocol.SyncedStickerPack,
    ): StickerPackSyncSource.UploadPlan =
        planStickerPackUpload(pack, replaceExisting = false)

    override suspend fun planStickerPackUpload(
        pack: SyncProtocol.SyncedStickerPack,
        replaceExisting: Boolean,
    ): StickerPackSyncSource.UploadPlan =
        when (
            stickerPackRepository.checkUploadedPack(
                pack.toDomain(),
                replaceExisting,
            )
        ) {
            StickerPackUploadStatus.ABSENT -> StickerPackSyncSource.UploadPlan.PullFiles
            StickerPackUploadStatus.IDENTICAL -> {
                // Identical content: apply the announcement's
                // metadata now (a rename made on the linked
                // device before its first upload wins), then
                // confirm. A failed metadata write still
                // confirms — the hub holds the pack either way
                // and the snapshot reconciles the title.
                runCatching {
                    stickerPackRepository.installUploadedPack(pack.toDomain(), emptyMap(), false)
                }
                StickerPackSyncSource.UploadPlan.AlreadyPresent
            }
            StickerPackUploadStatus.CONFLICT -> StickerPackSyncSource.UploadPlan.Conflict
            StickerPackUploadStatus.INVALID -> StickerPackSyncSource.UploadPlan.Invalid
        }

    override suspend fun installUploadedStickerPack(
        pack: SyncProtocol.SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
    ): Boolean = installUploadedStickerPack(pack, stickerBytes, replaceExisting = false)

    override suspend fun installUploadedStickerPack(
        pack: SyncProtocol.SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
        replaceExisting: Boolean,
    ): Boolean = stickerPackRepository.installUploadedPack(
        pack.toDomain(),
        stickerBytes,
        replaceExisting,
    )

    override suspend fun renameStickerPack(packId: String, title: String): Boolean =
        stickerPackRepository.renamePackFromSync(packId, title)

    override suspend fun removeStickerPack(packId: String): Boolean =
        stickerPackRepository.removePackFromSync(packId)

    override suspend fun reorderStickerPacks(
        order: List<String>,
        builtinAfterPackId: String?,
    ): Boolean {
        stickerPackRepository.reorderPacksFromSync(order)
        // Null = an older linked device that does not carry
        // Relay Mix's spot; the hub keeps its own.
        if (builtinAfterPackId != null) {
            builtinStore.setPosition(builtinAfterPackId)
        }
        return true
    }

    override suspend fun setActiveStickerPacks(ids: List<String>): Boolean {
        stickerPackRepository.setActivePacksFromSync(ids)
        return true
    }

    override suspend fun stickerRecents(): SyncProtocol.StickerRecents =
        pickerRecentsStore.stickerRecentsState.first().toWire()

    override fun observeStickerRecents(): Flow<SyncProtocol.StickerRecents> =
        pickerRecentsStore.stickerRecentsState.map { it.toWire() }

    override suspend fun applyStickerRecents(
        value: SyncProtocol.SetStickerRecents,
    ): Boolean = pickerRecentsStore.replaceStickersFromSync(
        recents = value.recents.map {
            StickerRecent(packId = it.packId, file = it.file, emoji = it.emoji)
        },
        updatedAt = value.updatedAt,
        hubWinsTie = false,
    )

    private fun StickerRecentsState.toWire(): SyncProtocol.StickerRecents =
        SyncProtocol.StickerRecents(
            recents = recents.map {
                SyncProtocol.SyncedStickerRecent(
                    packId = it.packId,
                    file = it.file,
                    emoji = it.emoji,
                )
            },
            updatedAt = updatedAt,
        )

    /** Wire pack → domain pack (the upload announcement). */
    private fun SyncProtocol.SyncedStickerPack.toDomain(): SyncedStickerPack =
        SyncedStickerPack(
            id = id,
            title = title,
            author = author,
            coverFile = coverFile,
            createdAt = createdAt,
            signalPackKey = signalPackKey,
            // Malformed carried name dropped; omission
            // (older tablet) never erases a stored name.
            telegramSetName = validTelegramSetName(),
            relayCatalogSlug = validRelayCatalogSlug(),
            items = stickers.map { item ->
                SyncedStickerPackItem(
                    file = item.file,
                    emoji = item.emoji,
                    sizeBytes = item.sizeBytes,
                    sha256 = item.sha256,
                )
            },
        )

    private fun StickerPack.toWire(): SyncProtocol.SyncedStickerPack? {
        val stickers = items.mapNotNull { item ->
            val file = StickerPackFiles.stickerFile(context, id, item.file)
            val sha256 = sha256Hex(file) ?: return@mapNotNull null
            SyncProtocol.SyncedStickerPackItem(
                file = item.file,
                emoji = item.emoji,
                sizeBytes = file.length(),
                sha256 = sha256,
            )
        }
        if (stickers.isEmpty()) return null
        return SyncProtocol.SyncedStickerPack(
            id = id,
            title = title,
            author = author,
            coverFile = stickers.firstOrNull { it.file == coverFile }?.file ?: stickers.first().file,
            createdAt = createdAt,
            signalPackKey = signalPackKey,
            telegramSetName = validTelegramSetName(telegramSetName),
            relayCatalogSlug = validRelayCatalogSlug(relayCatalogSlug),
            stickers = stickers,
        )
    }

    /**
     * SHA-256 hex of a pack file, streamed and cached; `null`
     * when the file can't be read (missing, empty, IO error).
     */
    private fun sha256Hex(file: File): String? {
        if (!file.isFile || file.length() == 0L) return null
        val length = file.length()
        val modified = file.lastModified()
        hashCache[file.absolutePath]
            ?.takeIf { it.length == length && it.lastModified == modified }
            ?.let { return it.sha256 }
        val sha256 = try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(SyncProtocol.ATTACHMENT_CHUNK_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().toHex()
        } catch (e: Exception) {
            Timber.w(e, "RepositoryStickerPackSyncSource: pack file hash failed")
            return null
        }
        hashCache[file.absolutePath] = CachedHash(length, modified, sha256)
        return sha256
    }

    private data class CachedHash(val length: Long, val lastModified: Long, val sha256: String)
}

/** Lowercase hex, no separators — the wire's SHA-256 shape. */
private fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xFF
        chars[index * 2] = digits[value shr 4]
        chars[index * 2 + 1] = digits[value and 0x0F]
    }
    return chars.concatToString()
}
