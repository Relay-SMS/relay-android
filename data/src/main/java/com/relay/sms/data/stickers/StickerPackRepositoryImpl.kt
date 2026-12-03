/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.content.Context
import androidx.room.withTransaction
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.StickerPackDao
import com.relay.sms.data.local.db.entity.StickerPackEntity
import com.relay.sms.data.local.db.entity.StickerPackItemEntity
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round A — the [StickerPackRepository] implementation.
 *
 * The single write path for custom packs (same shape as
 * [com.relay.sms.data.categories.CustomCategoryRepositoryImpl]):
 * the gate runs first (SELF_IMPORT only), then dedup on the pack
 * id, then the files land in `filesDir/sticker_packs/<id>/` and the
 * Room rows land in one transaction. A file-write failure deletes
 * the half-written dir and reports IO_ERROR — a pack is never
 * half-installed. Removal deletes the Room rows first, then the dir;
 * already-sent stickers are unaffected (a sent sticker is a copy in
 * the MMS store, never a reference to the pack dir).
 *
 * Sticker Round B adds the linked-device mirror
 * ([applyPhoneSyncedPacks] / [storeSyncedStickerFile]): the hub
 * phone's pack set merges in as PHONE packs under the desktop's
 * merge rules (tombstones for local removals, locally imported
 * packs never touched), and removing a PHONE pack here records
 * the tombstone instead of reaching back to the phone.
 */
@Singleton
class StickerPackRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val dao: StickerPackDao,
    private val gate: com.relay.sms.domain.stickers.StickerPackGate,
    @IoDispatcher private val io: CoroutineDispatcher,
) : StickerPackRepository {

    /**
     * The manual pack order (Kristin 2026-12-03: drag-reorder
     * overrides alphabetical), one pack id per line in
     * `sticker_packs/pack-order.txt` beside the pack dirs — the
     * same plain-text shape as the removed-synced tombstones.
     * Loaded lazily on first observation; a corrupt/missing file
     * degrades to alphabetical.
     */
    private val manualOrder = MutableStateFlow<List<String>?>(null)

    override fun observeAll(): Flow<List<StickerPack>> =
        combine(dao.observeAllPacks(), dao.observeAllItems(), manualOrder) { packs, items, order ->
            val byPack = items.groupBy { it.packId }
            val domain = packs.map { pack ->
                withStoredSignalKey(pack.toDomain(byPack[pack.id].orEmpty()))
            }
            sortPacks(domain, order ?: readPackOrder().also { manualOrder.value = it })
        }.flowOn(io)

    override suspend fun reorderPacks(orderedIds: List<String>) {
        withContext(io) {
            val clean = orderedIds.distinct()
            runCatching {
                packOrderFile().parentFile?.mkdirs()
                packOrderFile().writeText(clean.joinToString("\n", postfix = "\n"))
            }
            manualOrder.value = clean
        }
    }

    private fun packOrderFile(): File =
        File(StickerPackFiles.packsDir(context), PACK_ORDER_FILE_NAME)

    private fun readPackOrder(): List<String> = runCatching {
        packOrderFile().readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())

    override suspend fun installedPackIds(): List<String> =
        withContext(io) { dao.allPackIds() }

    override suspend fun findById(id: String): StickerPack? = withContext(io) {
        val pack = dao.findPackById(id) ?: return@withContext null
        withStoredSignalKey(pack.toDomain(dao.itemsForPack(id)))
    }

    /**
     * The Signal pack key lives in the pack dir's `manifest.json`
     * (no Room column): packs installed from a link carry it there
     * so they can be sent on as that link. Read best-effort — a
     * missing or unreadable manifest just means "send as a file".
     */
    private fun withStoredSignalKey(pack: StickerPack): StickerPack {
        if (pack.signalPackKey != null) return pack
        val manifest = runCatching {
            parseRelayManifest(StickerPackFiles.manifestFile(context, pack.id).readBytes())
        }.getOrNull() ?: return pack
        val key = manifest.signalPackKey?.takeIf { it.isNotBlank() } ?: return pack
        return pack.copy(signalPackKey = key)
    }

    override suspend fun installAssembledPack(
        pack: StickerPack,
        stickerBytes: Map<String, ByteArray>,
        source: StickerPackInstallSource,
    ): StickerPackRepository.InstallResult = withContext(io) {
        if (source == StickerPackInstallSource.SELF_IMPORT && !gate.canAddStickerPack()) {
            return@withContext StickerPackRepository.InstallResult.GateRefused
        }
        val existing = dao.findPackById(pack.id)
        if (existing != null) {
            // Reinstalling must refresh the stored files, not just
            // report AlreadyInstalled: a pack installed by an older
            // build may hold flattened/stale sticker bytes, and
            // re-importing the same link is the user's repair path
            // (Kristin 2026-12-03: Signal animated stickers stayed
            // static after a reinstall because the files on disk
            // were never rewritten). Rows stay as they are; only
            // files for items the pack already has are overwritten.
            val existingItems = dao.itemsForPack(existing.id)
            runCatching {
                val dir = StickerPackFiles.packDir(context, existing.id).apply { mkdirs() }
                for (item in existingItems) {
                    val bytes = stickerBytes[item.file] ?: continue
                    File(dir, item.file).outputStream().use { it.write(bytes) }
                }
            }
            var full = withStoredSignalKey(existing.toDomain(existingItems))
            // A pack installed before pack keys were stored gains
            // its key when the user reinstalls from the link, so it
            // can be sent on as a link instead of a file.
            val newKey = pack.signalPackKey?.takeIf { it.isNotBlank() }
            if (full.signalPackKey == null && newKey != null) {
                val manifest = RelayPackManifest(
                    id = full.id,
                    title = full.title,
                    author = full.author,
                    cover = full.coverFile,
                    stickers = full.items.map { RelayPackSticker(file = it.file, emoji = it.emoji) },
                    signalPackKey = newKey,
                )
                val wrote = runCatching {
                    StickerPackFiles.manifestFile(context, full.id).outputStream().use {
                        it.write(manifest.toJsonBytes())
                    }
                }.isSuccess
                if (wrote) full = full.copy(signalPackKey = newKey)
            }
            // Installing a pack the user once removed from the
            // synced set clears its tombstone — it is a
            // deliberate local install now.
            clearTombstone(pack.id)
            return@withContext StickerPackRepository.InstallResult.AlreadyInstalled(full)
        }
        if (pack.items.isEmpty() || pack.title.isBlank()) {
            return@withContext StickerPackRepository.InstallResult.Rejected(
                StickerPackRepository.InstallRejection.EMPTY_PACK,
            )
        }
        val dir = StickerPackFiles.packDir(context, pack.id)
        val wrote = runCatching {
            dir.mkdirs()
            for (item in pack.items) {
                val bytes = stickerBytes[item.file]
                    ?: return@runCatching false
                File(dir, item.file).outputStream().use { it.write(bytes) }
            }
            val manifest = RelayPackManifest(
                id = pack.id,
                title = pack.title,
                author = pack.author,
                cover = pack.coverFile,
                stickers = pack.items.map { RelayPackSticker(file = it.file, emoji = it.emoji) },
                signalPackKey = pack.signalPackKey,
            )
            StickerPackFiles.manifestFile(context, pack.id).outputStream().use {
                it.write(manifest.toJsonBytes())
            }
            true
        }.getOrDefault(false)
        if (!wrote) {
            runCatching { dir.deleteRecursively() }
            return@withContext StickerPackRepository.InstallResult.Rejected(
                StickerPackRepository.InstallRejection.IO_ERROR,
            )
        }
        runCatching {
            database.withTransaction {
                dao.insertPackWithItems(
                    pack.toEntity(),
                    pack.items.map { it.toEntity(pack.id) },
                )
            }
        }.onFailure {
            runCatching { dir.deleteRecursively() }
            return@withContext StickerPackRepository.InstallResult.Rejected(
                StickerPackRepository.InstallRejection.IO_ERROR,
            )
        }
        clearTombstone(pack.id)
        StickerPackRepository.InstallResult.Installed(pack)
    }

    override suspend fun removePack(id: String) {
        withContext(io) {
            // Sticker Round B — removing a PHONE pack on a
            // linked device is local-only: the tombstone keeps
            // the hub's next snapshot from resurrecting it. The
            // pack stays on the phone.
            val existing = dao.findPackById(id)
            dao.deletePackById(id)
            runCatching { StickerPackFiles.packDir(context, id).deleteRecursively() }
            if (existing?.source == StickerPackSource.PHONE.name) addTombstone(id)
        }
    }

    override suspend fun renamePack(id: String, title: String) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        withContext(io) {
            val existing = dao.findPackById(id) ?: return@withContext
            dao.updatePackTitle(id, cleanTitle)
            // Keep the pack dir's manifest title in step (export
            // and the stored Signal key read it), preserving the
            // rest of the manifest as written.
            runCatching {
                val manifestFile = StickerPackFiles.manifestFile(context, id)
                val manifest = parseRelayManifest(manifestFile.readBytes())
                val updated = manifest?.copy(title = cleanTitle) ?: RelayPackManifest(
                    id = existing.id,
                    title = cleanTitle,
                    author = existing.author,
                    cover = existing.coverFile,
                    stickers = dao.itemsForPack(id).map {
                        RelayPackSticker(file = it.file, emoji = it.emoji)
                    },
                )
                manifestFile.outputStream().use { it.write(updated.toJsonBytes()) }
            }
        }
    }

    override suspend fun applyPhoneSyncedPacks(
        packs: List<SyncedStickerPack>,
    ): List<StickerPackFileRef> = withContext(io) {
        val valid = packs.filter { it.isValidSynced() }.distinctBy { it.id }
        val snapshotIds = valid.map { it.id }.toSet()
        val tombstones = readTombstones()
        val localById = dao.allPacks().associateBy { it.id }
        // A local PHONE pack absent from the snapshot was
        // removed on the phone: rows and files leave too.
        for (local in localById.values) {
            if (local.source == StickerPackSource.PHONE.name && local.id !in snapshotIds) {
                dao.deletePackById(local.id)
                runCatching { StickerPackFiles.packDir(context, local.id).deleteRecursively() }
            }
        }
        val needs = mutableListOf<StickerPackFileRef>()
        for (synced in valid) {
            val existing = localById[synced.id]
            // A locally imported pack is never touched, even on
            // an id collision — the local copy stays.
            val locallyImported = existing != null && existing.source != StickerPackSource.PHONE.name
            if (synced.id !in tombstones && !locallyImported) {
                needs += upsertSyncedPack(synced)
            }
        }
        needs
    }

    /**
     * One snapshot pack into the store: metadata rows first
     * (one transaction), then the manifest, stale-file prune,
     * and the fetch-need scan. Returns the files still needed.
     */
    private suspend fun upsertSyncedPack(synced: SyncedStickerPack): List<StickerPackFileRef> {
        val cover = synced.items.firstOrNull { it.file == synced.coverFile }?.file
            ?: synced.items.first().file
        dao.replacePackWithItems(
            StickerPackEntity(
                id = synced.id,
                title = synced.title.trim(),
                author = synced.author?.trim()?.takeIf { it.isNotEmpty() },
                coverFile = cover,
                source = StickerPackSource.PHONE.name,
                createdAt = synced.createdAt,
                stickerCount = synced.items.size,
            ),
            synced.items.mapIndexed { index, item ->
                StickerPackItemEntity(
                    packId = synced.id,
                    file = item.file,
                    emoji = item.emoji.trim().ifEmpty { StickerPackImporter.DEFAULT_EMOJI },
                    sortOrder = index,
                )
            },
        )
        val dir = StickerPackFiles.packDir(context, synced.id).apply { mkdirs() }
        runCatching {
            val manifest = RelayPackManifest(
                id = synced.id,
                title = synced.title.trim(),
                author = synced.author?.trim()?.takeIf { it.isNotEmpty() },
                cover = cover,
                stickers = synced.items.map {
                    RelayPackSticker(
                        file = it.file,
                        emoji = it.emoji.trim().ifEmpty { StickerPackImporter.DEFAULT_EMOJI },
                    )
                },
            )
            StickerPackFiles.manifestFile(context, synced.id).outputStream().use {
                it.write(manifest.toJsonBytes())
            }
        }
        // A sticker the hub dropped from the pack leaves the
        // dir too — the snapshot's item list is the whole set.
        val keep = synced.items.map { it.file }.toSet() + StickerPackLimits.MANIFEST_FILE_NAME
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in keep) runCatching { file.delete() }
        }
        return synced.items
            .filter { item -> stickerFileNeedsFetch(File(dir, item.file), item) }
            .map { item -> StickerPackFileRef(synced.id, item.file) }
    }

    override suspend fun storeSyncedStickerFile(
        packId: String,
        file: String,
        bytes: ByteArray,
    ): Boolean = withContext(io) {
        if (!isSafePackComponent(packId) || !isSafePackComponent(file) || bytes.isEmpty()) {
            return@withContext false
        }
        val pack = dao.findPackById(packId)
            ?.takeIf { it.source == StickerPackSource.PHONE.name }
            ?: return@withContext false
        if (dao.itemsForPack(pack.id).none { it.file == file }) return@withContext false
        runCatching {
            val dir = StickerPackFiles.packDir(context, pack.id).apply { mkdirs() }
            // Write-then-rename: a crash mid-write never leaves
            // a torn sticker the picker would try to render.
            val temp = File(dir, "$file.part")
            temp.outputStream().use { it.write(bytes) }
            check(temp.renameTo(File(dir, file))) { "rename failed" }
            true
        }.getOrDefault(false)
    }

    // -- Sticker Round B: removed-synced tombstones -------------------
    // One pack id per line in `sticker_packs/removed-synced.txt`,
    // beside the pack dirs. Plain text on purpose: the set is
    // tiny, and a corrupt file degrades to "no tombstones" (the
    // next snapshot re-mirrors a removed pack — annoying, never
    // destructive).

    private fun tombstoneFile(): File =
        File(StickerPackFiles.packsDir(context), REMOVED_SYNCED_FILE_NAME)

    private fun readTombstones(): Set<String> = runCatching {
        tombstoneFile().readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    private fun addTombstone(id: String) {
        val updated = readTombstones() + id
        runCatching {
            tombstoneFile().parentFile?.mkdirs()
            tombstoneFile().writeText(updated.sorted().joinToString("\n", postfix = "\n"))
        }
    }

    private fun clearTombstone(id: String) {
        val current = readTombstones()
        if (id !in current) return
        runCatching {
            val updated = current - id
            if (updated.isEmpty()) {
                tombstoneFile().delete()
            } else {
                tombstoneFile().writeText(updated.sorted().joinToString("\n", postfix = "\n"))
            }
        }
    }

    private companion object {
        const val REMOVED_SYNCED_FILE_NAME = "removed-synced.txt"
        const val PACK_ORDER_FILE_NAME = "pack-order.txt"
    }

    override suspend fun exportPackZip(id: String): ByteArray? = withContext(io) {
        val pack = findById(id) ?: return@withContext null
        val dir = StickerPackFiles.packDir(context, id)
        val bytes = pack.items.mapNotNull { item ->
            val file = File(dir, item.file)
            if (file.exists()) item.file to file.readBytes() else null
        }.toMap()
        if (bytes.size != pack.items.size) return@withContext null
        runCatching { StickerPackImporter.buildExportZip(pack, bytes) }.getOrNull()
    }
}

private fun StickerPackEntity.toDomain(items: List<StickerPackItemEntity>): StickerPack =
    StickerPack(
        id = id,
        title = title,
        author = author,
        coverFile = coverFile,
        source = runCatching { StickerPackSource.valueOf(source) }
            .getOrDefault(StickerPackSource.IMPORTED),
        createdAt = createdAt,
        stickerCount = stickerCount,
        items = items.sortedBy { it.sortOrder }.map {
            StickerPackItem(file = it.file, emoji = it.emoji, sortOrder = it.sortOrder)
        },
    )

private fun StickerPack.toEntity(): StickerPackEntity =
    StickerPackEntity(
        id = id,
        title = title,
        author = author,
        coverFile = coverFile,
        source = source.name,
        createdAt = createdAt,
        stickerCount = items.size,
    )

private fun StickerPackItem.toEntity(packId: String): StickerPackItemEntity =
    StickerPackItemEntity(packId = packId, file = file, emoji = emoji, sortOrder = sortOrder)

/**
 * Sticker Round B — whether a synced pack entry may enter the
 * store: a safe id, a non-blank title, and 1..200 stickers
 * (the import cap) with safe file names, sticker extensions,
 * and no duplicates. The hub only ever sends valid packs; an
 * invalid entry is skipped, never stored — the desktop's
 * snapshot parser drops bad entries the same way.
 */
private fun SyncedStickerPack.isValidSynced(): Boolean =
    isSafePackComponent(id) &&
        title.isNotBlank() &&
        items.isNotEmpty() &&
        items.size <= StickerPackLimits.MAX_STICKERS_PER_PACK &&
        items.all { item ->
            isSafePackComponent(item.file) &&
                item.file.substringAfterLast('.', "").lowercase() in
                StickerPackLimits.SUPPORTED_EXTENSIONS
        } &&
        items.distinctBy { it.file }.size == items.size

/**
 * One pack path component (a pack id or a sticker file name):
 * non-empty, at most 128 chars, no path separator, never
 * `.` / `..`, never dot-leading. The same rule the hub and
 * the desktop apply — a synced name must never escape the
 * pack dir. (Duplicated here because the data module cannot
 * see the app module's sync protocol.)
 */
private fun isSafePackComponent(name: String): Boolean =
    name.isNotEmpty() &&
        name.length <= 128 &&
        !name.contains('/') &&
        !name.contains('\\') &&
        name != "." &&
        name != ".." &&
        !name.startsWith(".")

/**
 * Whether a mirrored sticker file must be (re)fetched: missing
 * or empty on disk, a size the snapshot contradicts, or a
 * SHA-256 that differs from the snapshot's claim. No claimed
 * digest means a present file is kept as-is.
 */
private fun stickerFileNeedsFetch(file: File, item: SyncedStickerPackItem): Boolean {
    if (!file.isFile || file.length() == 0L) return true
    val sha256 = item.sha256?.takeIf { it.isNotBlank() } ?: return false
    if (item.sizeBytes > 0L && file.length() != item.sizeBytes) return true
    return sha256Hex(file) != sha256.lowercase()
}

/** SHA-256 hex of a file, streamed; `null` when it can't be read. */
@Suppress("SwallowedException") // An unreadable file is an expected answer here: null means re-fetch.
private fun sha256Hex(file: File): String? = try {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
} catch (e: Exception) {
    null
}

/**
 * Pack display order: packs named in [manualOrder] first, in that
 * order; the rest (new installs, or every pack before the user
 * ever reorders) alphabetical by title, case-insensitive. Pure,
 * unit-tested.
 */
internal fun sortPacks(packs: List<StickerPack>, manualOrder: List<String>): List<StickerPack> {
    if (manualOrder.isEmpty()) {
        return packs.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
    }
    val rank = manualOrder.withIndex().associate { (index, id) -> id to index }
    return packs.sortedWith(
        compareBy<StickerPack> { rank[it.id] ?: Int.MAX_VALUE }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
    )
}
