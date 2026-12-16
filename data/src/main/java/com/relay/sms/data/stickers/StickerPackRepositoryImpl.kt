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
import com.relay.sms.domain.stickers.PendingStickerPackChanges
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.StickerPackUploadStatus
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * the creation gate runs first (custom creation is Pro only;
 * Signal / Telegram / received installs are Free), then dedup
 * on the pack id, then the files land in
 * `filesDir/sticker_packs/<id>/` and the
 * Room rows land in one transaction. A file-write failure deletes
 * the half-written dir and reports IO_ERROR — a pack is never
 * half-installed. Removal deletes the Room rows first, then the dir;
 * already-sent stickers are unaffected (a sent sticker is a copy in
 * the MMS store, never a reference to the pack dir).
 *
 * Sticker Round B adds the linked-device mirror
 * ([applyPhoneSyncedPacks] / [storeSyncedStickerFile]): the hub
 * phone's pack set merges in as PHONE packs under the desktop's
 * merge rules. Tablet pack upload adds the reverse: locally
 * installed packs announce to the hub (the hub installs them
 * through [installUploadedPack]), and rename / remove / reorder
 * of synced packs queue as pending changes beside the pack dirs
 * until the hub confirms them — the same plain-text shape as
 * the manual order and the removed-synced tombstones.
 */
@Singleton
class StickerPackRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val dao: StickerPackDao,
    private val gate: com.relay.sms.domain.stickers.StickerPackGate,
    @IoDispatcher private val io: CoroutineDispatcher,
) : StickerPackRepository {

    private val orderStore = StickerPackOrderStore { packsDir() }

    private val activeStore = StickerPackActiveStore { packsDir() }

    /**
     * Serializes hub-side upload installs: two linked devices
     * announcing the same new pack id with different content
     * must not both pass the absent check and overwrite each
     * other's files — the second install re-checks under the
     * lock and answers conflict.
     */
    private val uploadMutex = Mutex()

    /**
     * Bumped on every durable pending-change write that the
     * conflict prompt or the sync reconcile must react to
     * without a pack-table change (conflict recorded /
     * prompted / resolved, snapshot merge). Backs
     * [observePendingStickerPackChanges].
     */
    private val pendingVersion = MutableStateFlow(0)

    override fun observeAll(): Flow<List<StickerPack>> =
        combine(
            dao.observeAllPacks(),
            dao.observeAllItems(),
            orderStore.manualOrder,
            activeStore.activeIds,
        ) { packs, items, order, storedActive ->
            val byPack = items.groupBy { it.packId }
            val domain = packs.map { pack ->
                withStoredPackLinkSources(context, pack.toDomain(byPack[pack.id].orEmpty()))
            }
            val sorted = sortPacks(
                domain,
                order ?: orderStore.read().also { orderStore.manualOrder.value = it },
            )
            activeStore.annotate(sorted, storedActive, gate.isPro())
        }.flowOn(io)

    override suspend fun storedActivePackIds(): List<String>? =
        withContext(io) { activeStore.read() }

    override suspend fun setPackActive(id: String, active: Boolean): Boolean =
        withContext(io) {
            val packs = sortPacks(
                dao.allPacks().map { it.toDomain(emptyList()) },
                orderStore.read(),
            )
            if (packs.none { it.id == id }) return@withContext false
            val updated = activeStore.toggled(
                packs.map { it.id },
                id,
                active,
                gate.isPro(),
            ) ?: return@withContext false
            activeStore.write(updated)
            // Pending record replays the choice to the hub from
            // a linked device; on the hub the snapshot carries it.
            writePendingActiveIds(packsDir(), updated)
            pendingVersion.value += 1
            true
        }

    override suspend fun applySyncedActivePackIds(ids: List<String>?) {
        if (ids == null) return
        withContext(io) {
            val pending = readPendingActiveIds(packsDir())
            if (pending != null) {
                if (pending == ids) {
                    clearPendingActiveIds(packsDir())
                    pendingVersion.value += 1
                }
                return@withContext
            }
            activeStore.write(ids.distinct())
        }
    }

    override suspend fun setActivePacksFromSync(ids: List<String>) {
        withContext(io) {
            val existing = dao.allPackIds().toSet()
            val clean = com.relay.sms.domain.stickers.StickerPackAccessPolicy
                .activeIds(
                    ids.filter { it in existing },
                    ids.filter { it in existing },
                    gate.isPro(),
                )
            activeStore.write(clean)
        }
    }

    override suspend fun reorderPacks(orderedIds: List<String>) {
        withContext(io) {
            val clean = orderedIds.distinct()
            orderStore.write(clean)
            // The pending record is what replays this order to
            // the hub from a linked device; on the hub itself it
            // is never replayed (its snapshot carries the order).
            writeIdList(packsDir().pendingOrderFile(), clean)
        }
    }

    private fun packsDir(): File = StickerPackFiles.packsDir(context)

    override suspend fun installedPackIds(): List<String> =
        withContext(io) { dao.allPackIds() }

    override suspend fun findById(id: String): StickerPack? = withContext(io) {
        val pack = dao.findPackById(id) ?: return@withContext null
        withStoredPackLinkSources(context, pack.toDomain(dao.itemsForPack(id)))
    }

    override suspend fun installAssembledPack(
        pack: StickerPack,
        stickerBytes: Map<String, ByteArray>,
        source: StickerPackInstallSource,
    ): StickerPackRepository.InstallResult = withContext(io) {
        // Creation gate (Kristin 2026-12-14), enforced at the
        // store so no entry point bypasses it: creating a
        // custom pack (own ZIP / images) is Pro only. Signal,
        // Telegram and received packs install on Free at any
        // count, and nothing is ever deleted on a lapse. A
        // new pack becomes active only when a Free slot is
        // free; otherwise it lands inactive, visible dimmed,
        // behind the drawer's too-many-packs overlay.
        if (!com.relay.sms.domain.stickers.StickerPackAccessPolicy
                .canInstall(source, gate.isPro())
        ) {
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
            var full = withStoredPackLinkSources(context, existing.toDomain(existingItems))
            // A pack installed before link sources were stored
            // gains its Signal key / Telegram set name when the
            // user reinstalls from the link, so it can be sent
            // on as a link instead of a file. A stored source
            // is never overwritten or erased by a reinstall
            // that carries none (or only the other kind).
            val newKey = pack.signalPackKey?.takeIf { it.isNotBlank() }
            val newSetName = validTelegramSetName(pack.telegramSetName)
            val newSlug = validRelayCatalogSlug(pack.relayCatalogSlug)
            val gainsKey = full.signalPackKey == null && newKey != null
            val gainsSetName = full.telegramSetName == null && newSetName != null
            val gainsSlug = full.relayCatalogSlug == null && newSlug != null
            if (gainsKey || gainsSetName || gainsSlug) {
                val manifest = RelayPackManifest(
                    id = full.id,
                    title = full.title,
                    author = full.author,
                    cover = full.coverFile,
                    stickers = full.items.map { RelayPackSticker(file = it.file, emoji = it.emoji) },
                    signalPackKey = full.signalPackKey ?: newKey,
                    telegramSetName = full.telegramSetName ?: newSetName,
                    relayCatalogSlug = full.relayCatalogSlug ?: newSlug,
                )
                val wrote = runCatching {
                    StickerPackFiles.manifestFile(context, full.id).outputStream().use {
                        it.write(manifest.toJsonBytes())
                    }
                }.isSuccess
                if (wrote) {
                    full = full.copy(
                        signalPackKey = manifest.signalPackKey,
                        telegramSetName = manifest.telegramSetName,
                        relayCatalogSlug = manifest.relayCatalogSlug,
                    )
                }
            }
            // Installing a pack the user once removed from the
            // synced set clears its tombstone — it is a
            // deliberate local install now.
            packsDir().clearTombstone(pack.id)
            packsDir().clearConflict(pack.id)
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
                telegramSetName = validTelegramSetName(pack.telegramSetName),
                relayCatalogSlug = validRelayCatalogSlug(pack.relayCatalogSlug),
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
        packsDir().clearTombstone(pack.id)
        packsDir().clearConflict(pack.id)
        // Active only when a slot is free; otherwise the pack
        // is installed inactive (dimmed, PRO, swappable).
        val others = sortPacks(
            dao.allPacks().filter { it.id != pack.id }
                .map { it.toDomain(emptyList()) },
            orderStore.read(),
        ).map { it.id }
        val currentActive = com.relay.sms.domain.stickers
            .StickerPackAccessPolicy
            .activeIds(others, activeStore.read(), gate.isPro())
        val nowActive = com.relay.sms.domain.stickers
            .StickerPackAccessPolicy
            .canActivate(currentActive.size, gate.isPro())
        if (nowActive) activeStore.write(currentActive + pack.id)
        StickerPackRepository.InstallResult.Installed(
            pack.copy(active = nowActive),
        )
    }

    override suspend fun removePack(id: String) {
        withContext(io) {
            // Removing a PHONE pack on a linked device records
            // a pending removal: the tombstone keeps the hub's
            // next snapshot from resurrecting it before the
            // removal replays to the hub. A locally installed
            // pack that never uploaded leaves no record — the
            // hub never held it.
            val existing = dao.findPackById(id)
            dao.deletePackById(id)
            runCatching { StickerPackFiles.packDir(context, id).deleteRecursively() }
            if (existing?.source == StickerPackSource.PHONE.name) packsDir().addTombstone(id)
            packsDir().clearPendingRename(id)
            packsDir().clearConflict(id)
        }
    }

    override suspend fun removePackFromSync(id: String): Boolean = withContext(io) {
        // Hub side: the removal is authoritative here, so no
        // tombstone — and any stale local records for the id go.
        dao.deletePackById(id)
        runCatching { StickerPackFiles.packDir(context, id).deleteRecursively() }
        packsDir().clearTombstone(id)
        packsDir().clearPendingRename(id)
        packsDir().clearConflict(id)
        true
    }

    override suspend fun renamePack(id: String, title: String) {
        renamePackInternal(id, title, recordPending = true)
    }

    override suspend fun renamePackFromSync(id: String, title: String): Boolean =
        renamePackInternal(id, title, recordPending = false)

    /**
     * The rename itself. [recordPending] is the linked-device
     * path: renaming a PHONE pack queues the new title for the
     * hub. The hub applying a linked device's rename passes
     * false — its snapshot is the confirmation, and a pending
     * record on the hub would never replay. Answers whether
     * the pack exists (and the title was usable).
     */
    private suspend fun renamePackInternal(
        id: String,
        title: String,
        recordPending: Boolean,
    ): Boolean {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return false
        return withContext(io) {
            val existing = dao.findPackById(id) ?: return@withContext false
            dao.updatePackTitle(id, cleanTitle)
            if (recordPending && existing.source == StickerPackSource.PHONE.name) {
                packsDir().recordPendingRename(id, cleanTitle)
            }
            // Keep the pack dir's manifest title in step (export
            // and the stored link sources read it), preserving the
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
            true
        }
    }

    override suspend fun applyPhoneSyncedPacks(
        packs: List<SyncedStickerPack>,
        order: List<String>,
        activePackIds: List<String>?,
    ): List<StickerPackFileRef> = withContext(io) {
        val valid = packs.filter { it.isValidSynced() }.distinctBy { it.id }
        val snapshotIds = valid.map { it.id }.toSet()
        val tombstones = packsDir().readTombstones()
        // A tombstone the snapshot no longer lists is confirmed:
        // the hub applied the removal (or never held the pack).
        for (id in tombstones - snapshotIds) packsDir().clearTombstone(id)
        val pendingRenames = packsDir().readPendingRenames()
        val localById = dao.allPacks().associateBy { it.id }
        // A local PHONE pack absent from the snapshot was
        // removed on the phone: rows and files leave too.
        for (local in localById.values) {
            if (local.source == StickerPackSource.PHONE.name && local.id !in snapshotIds) {
                dao.deletePackById(local.id)
                runCatching { StickerPackFiles.packDir(context, local.id).deleteRecursively() }
                packsDir().clearPendingRename(local.id)
            }
        }
        val conflicts = packsDir().readConflicts().toMutableSet()
        val needs = mutableListOf<StickerPackFileRef>()
        suspend fun mergeOne(synced: SyncedStickerPack): List<StickerPackFileRef> {
            if (synced.id in tombstones) return emptyList()
            val existing = localById[synced.id]
            if (existing != null && existing.source != StickerPackSource.PHONE.name) {
                // Same id on both sides. Identical sticker
                // content is the same pack: adopt it as a PHONE
                // pack (the hub already holds it), keeping a
                // differing local title as a pending rename.
                // Different content is a conflict: the local
                // pack stays untouched and local-only.
                if (!context.contentIdentical(dao, existing, synced)) {
                    conflicts += synced.id
                    return emptyList()
                }
                conflicts.remove(synced.id)
                val localTitle = existing.title.trim()
                val hubTitle = synced.title.trim()
                if (localTitle != hubTitle) packsDir().recordPendingRename(synced.id, localTitle)
                return context.upsertSyncedPack(
                    dao,
                    synced,
                    source = StickerPackSource.PHONE,
                    titleOverride = localTitle.takeIf { it != hubTitle }
                        ?: pendingRenames[synced.id]?.takeIf { it != hubTitle },
                )
            }
            conflicts.remove(synced.id)
            val pendingTitle = pendingRenames[synced.id]
            if (pendingTitle != null && pendingTitle == synced.title.trim()) {
                // The snapshot carries the renamed title: the
                // hub confirmed the pending rename.
                packsDir().clearPendingRename(synced.id)
            }
            return context.upsertSyncedPack(
                dao,
                synced,
                source = StickerPackSource.PHONE,
                titleOverride = pendingTitle?.takeIf { it != synced.title.trim() },
            )
        }
        for (synced in valid) {
            needs += mergeOne(synced)
        }
        // A conflict stands only while the hub lists the id and
        // the local pack is still locally sourced; anything else
        // (hub removed its copy, pack adopted or removed) frees
        // the pack to upload again.
        val localAfter = dao.allPacks().associateBy { it.id }
        val standingConflicts = conflicts.filter { id ->
            id in snapshotIds &&
                localAfter[id]?.source != null &&
                localAfter[id]?.source != StickerPackSource.PHONE.name
        }.toSet()
        packsDir().writeConflicts(standingConflicts)
        // Prompted / queued-resolution records live and die
        // with their conflict: a conflict that cleared (hub
        // removed its copy, pack adopted) must prompt afresh
        // if it ever conflicts again, and a queued replace
        // for a gone conflict must never fire.
        packsDir().pruneConflictRecords(standingConflicts)
        applySnapshotOrder(order, snapshotIds, localAfter.keys)
        applySyncedActivePackIds(activePackIds)
        pendingVersion.value += 1
        needs
    }

    /**
     * The hub's display order into the local manual order. A
     * pending local reorder wins until the snapshot carries
     * exactly that order (the hub confirmed it); local-only
     * packs (not yet uploaded, or conflicted) keep their
     * relative place in the merged order. An empty [order] is
     * an older hub that sends none: the local order stands.
     */
    private fun applySnapshotOrder(
        order: List<String>,
        snapshotIds: Set<String>,
        localIds: Set<String>,
    ) {
        val cleanOrder = order.distinct().filter { it in snapshotIds }
        if (cleanOrder.isEmpty()) return
        val pendingOrder = packsDir().readPendingOrder()
        if (pendingOrder != null) {
            if (pendingOrder == cleanOrder) {
                packsDir().clearPendingOrderFile()
            } else {
                return
            }
        }
        val localOnly = localIds - snapshotIds
        orderStore.write(mergeSnapshotOrder(orderStore.read(), cleanOrder, localOnly))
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

    // -- Tablet pack upload: pending changes + hub-side install -----

    override suspend fun pendingStickerPackChanges(): PendingStickerPackChanges =
        withContext(io) { packsDir().readPendingChanges() }

    override fun observePendingStickerPackChanges(): Flow<PendingStickerPackChanges> =
        pendingVersion.map { packsDir().readPendingChanges() }.flowOn(io)

    override suspend fun markStickerPackConflictPrompted(id: String) {
        withContext(io) {
            if (id !in packsDir().readConflicts()) return@withContext
            val prompted = packsDir().readPromptedConflicts()
            if (id !in prompted) {
                packsDir().writePromptedConflicts(prompted + id)
                pendingVersion.value += 1
            }
        }
    }

    override suspend fun resolveStickerPackConflict(
        id: String,
        resolution: StickerPackConflictResolution,
    ): Boolean = withContext(io) {
        if (id !in packsDir().readConflicts()) return@withContext false
        val existing = dao.findPackById(id) ?: return@withContext false
        if (existing.source == StickerPackSource.PHONE.name) {
            return@withContext false
        }
        val resolved = when (resolution) {
            StickerPackConflictResolution.REPLACE_PHONE -> {
                // Queue only: the sync layer announces with the
                // explicit replace flag on (re)connect, and the
                // hub's confirmation clears the conflict.
                packsDir().recordConflictResolution(id, resolution)
                true
            }
            StickerPackConflictResolution.KEEP_PHONE -> {
                // Discard this copy WITHOUT a tombstone: a
                // tombstone would replay a removal to the hub
                // and delete the phone's pack — the opposite
                // of the choice. The next snapshot mirrors
                // the phone's pack down into the freed id.
                dao.deletePackById(id)
                runCatching {
                    StickerPackFiles.packDir(context, id).deleteRecursively()
                }
                packsDir().clearPendingRename(id)
                packsDir().clearConflict(id)
                true
            }
            StickerPackConflictResolution.KEEP_BOTH ->
                context.keepBothConflictCopy(dao, existing, orderStore::read, orderStore::write)
        }
        if (resolved) pendingVersion.value += 1
        resolved
    }

    override suspend fun clearPendingStickerPackRemoval(id: String) {
        withContext(io) { packsDir().clearTombstone(id) }
    }

    override suspend fun clearPendingStickerPackRename(id: String, title: String) {
        withContext(io) {
            if (packsDir().readPendingRenames()[id] == title) packsDir().clearPendingRename(id)
        }
    }

    override suspend fun clearPendingStickerPackOrder(order: List<String>) {
        withContext(io) {
            if (packsDir().readPendingOrder() == order) packsDir().clearPendingOrderFile()
        }
    }

    override suspend fun markPackSyncedFromHub(id: String) {
        withContext(io) {
            if (dao.findPackById(id) != null) {
                dao.updatePackSource(id, StickerPackSource.PHONE.name)
            }
            packsDir().clearConflict(id)
            pendingVersion.value += 1
        }
    }

    override suspend fun markPackSyncConflict(id: String) {
        withContext(io) {
            val conflicts = packsDir().readConflicts()
            if (id !in conflicts) {
                packsDir().writeConflicts(conflicts + id)
                pendingVersion.value += 1
            }
        }
    }

    override suspend fun readPackFile(packId: String, file: String): ByteArray? =
        withContext(io) {
            if (!isSafePackComponent(packId) || !isSafePackComponent(file)) {
                return@withContext null
            }
            val pack = dao.findPackById(packId) ?: return@withContext null
            if (dao.itemsForPack(pack.id).none { it.file == file }) {
                return@withContext null
            }
            val stickerFile = File(StickerPackFiles.packDir(context, pack.id), file)
            if (!stickerFile.isFile ||
                stickerFile.length() == 0L ||
                stickerFile.length() > StickerPackLimits.MAX_SYNCED_STICKER_BYTES
            ) {
                return@withContext null
            }
            runCatching { stickerFile.readBytes() }.getOrNull()
        }

    override suspend fun checkUploadedPack(
        pack: SyncedStickerPack,
    ): StickerPackUploadStatus = checkUploadedPack(pack, replaceExisting = false)

    override suspend fun checkUploadedPack(
        pack: SyncedStickerPack,
        replaceExisting: Boolean,
    ): StickerPackUploadStatus = withContext(io) {
        context.uploadStatus(dao, pack, replaceExisting)
    }

    override suspend fun installUploadedPack(
        pack: SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
    ): Boolean = installUploadedPack(pack, stickerBytes, replaceExisting = false)

    override suspend fun installUploadedPack(
        pack: SyncedStickerPack,
        stickerBytes: Map<String, ByteArray>,
        replaceExisting: Boolean,
    ): Boolean = withContext(io) {
        uploadMutex.withLock {
            when (context.uploadStatus(dao, pack, replaceExisting)) {
                StickerPackUploadStatus.INVALID,
                StickerPackUploadStatus.CONFLICT,
                -> false
                StickerPackUploadStatus.IDENTICAL -> {
                    // Same content: the announcement's metadata
                    // (title, author, cover, emoji order) wins,
                    // the stored source stays.
                    val existing = dao.findPackById(pack.id)
                    val source = existing?.source
                        ?.let { runCatching { StickerPackSource.valueOf(it) }.getOrNull() }
                        ?: StickerPackSource.RECEIVED
                    context.upsertSyncedPack(dao, pack, source = source)
                    packsDir().clearTombstone(pack.id)
                    packsDir().clearConflict(pack.id)
                    true
                }
                StickerPackUploadStatus.ABSENT -> {
                    val existing = dao.findPackById(pack.id)
                    if (existing == null) {
                        context.installUploadedAbsent(dao, pack, stickerBytes)
                    } else {
                        // Explicit replace of a different pack:
                        // staged overwrite, hub pack untouched
                        // on any failure.
                        context.replaceUploadedPack(dao, pack, stickerBytes)
                    }
                }
            }
        }
    }

    override suspend fun reorderPacksFromSync(order: List<String>) {
        withContext(io) {
            val packs = dao.allPacks()
            val existingIds = packs.map { it.id }.toSet()
            val named = order.distinct().filter { it in existingIds }
            val rest = sortPacks(
                packs.map { it.toDomain(emptyList()) },
                orderStore.read(),
            ).map { it.id }.filter { it !in named }
            orderStore.write(named + rest)
        }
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

private const val REMOVED_SYNCED_FILE_NAME = "removed-synced.txt"
private const val PENDING_RENAMES_FILE_NAME = "pending-renames.txt"
private const val PENDING_ORDER_FILE_NAME = "pending-order.txt"
private const val PENDING_ACTIVE_FILE_NAME = "pending-active.txt"

// -- Pending pack changes: plain-text records beside the pack dirs --
// Removed-synced tombstones (pending removals), pending
// renames, the pending order and sync conflicts: one record
// per line beside the pack dirs, the manual order's shape.
// Plain text on purpose: the sets are tiny, and a corrupt
// file degrades to "nothing pending" (the next snapshot
// reconciles — annoying, never destructive).

private fun File.tombstoneFile(): File =
    File(this, REMOVED_SYNCED_FILE_NAME)

internal fun File.readTombstones(): Set<String> = runCatching {
    tombstoneFile().readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}.getOrDefault(emptySet())

private fun File.addTombstone(id: String) {
    val updated = readTombstones() + id
    runCatching {
        tombstoneFile().parentFile?.mkdirs()
        tombstoneFile().writeText(updated.sorted().joinToString("\n", postfix = "\n"))
    }
}

internal fun File.clearTombstone(id: String) {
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

private fun File.pendingRenamesFile(): File =
    File(this, PENDING_RENAMES_FILE_NAME)

/** Pending renames, pack id → title (`id<TAB>title` per line). */
internal fun File.readPendingRenames(): Map<String, String> = runCatching {
    pendingRenamesFile().readLines().mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) {
            null
        } else {
            line.substring(0, tab) to line.substring(tab + 1)
        }
    }.filter { it.second.isNotBlank() }.toMap()
}.getOrDefault(emptyMap())

private fun File.writePendingRenames(renames: Map<String, String>) {
    runCatching {
        if (renames.isEmpty()) {
            pendingRenamesFile().delete()
        } else {
            pendingRenamesFile().parentFile?.mkdirs()
            pendingRenamesFile().writeText(
                renames.entries.sortedBy { it.key }
                    .joinToString("\n", postfix = "\n") { (id, title) ->
                        "$id\t${title.replace('\t', ' ').replace('\n', ' ')}"
                    },
            )
        }
    }
}

private fun File.recordPendingRename(id: String, title: String) {
    writePendingRenames(readPendingRenames() + (id to title))
}

internal fun File.clearPendingRename(id: String) {
    val current = readPendingRenames()
    if (id in current) writePendingRenames(current - id)
}

internal fun File.pendingOrderFile(): File =
    File(this, PENDING_ORDER_FILE_NAME)

/** The pending pack order, or null when none is recorded. */
internal fun File.readPendingOrder(): List<String>? =
    readIdList(pendingOrderFile()).takeIf { it.isNotEmpty() }

private fun File.clearPendingOrderFile() {
    runCatching { pendingOrderFile().delete() }
}

internal fun pendingActiveFile(dir: File): File =
    File(dir, PENDING_ACTIVE_FILE_NAME)

/** The pending active set, or null when none is recorded. */
internal fun readPendingActiveIds(dir: File): List<String>? =
    if (pendingActiveFile(dir).exists()) {
        readIdList(pendingActiveFile(dir))
    } else {
        null
    }

internal fun writePendingActiveIds(dir: File, ids: List<String>) {
    runCatching {
        pendingActiveFile(dir).parentFile?.mkdirs()
        pendingActiveFile(dir).writeText(
            ids.joinToString("\n", postfix = if (ids.isEmpty()) "" else "\n"),
        )
    }
}

internal fun clearPendingActiveIds(dir: File) {
    runCatching { pendingActiveFile(dir).delete() }
}

/** One id per line; a missing/corrupt file reads as empty. */
internal fun readIdList(file: File): List<String> = runCatching {
    file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
}.getOrDefault(emptyList())

/** Writes one id per line; an empty list deletes the file. */
internal fun writeIdList(file: File, ids: List<String>) {
    runCatching {
        if (ids.isEmpty()) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(ids.joinToString("\n", postfix = "\n"))
        }
    }
}

/**
 * Whether the stored pack and the announced/snapshot pack
 * are the same content: the same sticker file set, and
 * every file on disk matching the claimed size + SHA-256.
 * A missing claim or an unreadable file is not identical —
 * sameness must be proven, never assumed.
 */
private suspend fun Context.contentIdentical(
    dao: StickerPackDao,
    existing: StickerPackEntity,
    synced: SyncedStickerPack,
): Boolean {
    val localItems = dao.itemsForPack(existing.id)
    if (localItems.map { it.file }.toSet() != synced.items.map { it.file }.toSet()) {
        return false
    }
    val dir = StickerPackFiles.packDir(this, existing.id)
    return synced.items.all { item ->
        val sha256 = item.sha256?.takeIf { it.isNotBlank() } ?: return@all false
        val file = File(dir, item.file)
        file.isFile &&
            item.sizeBytes > 0L &&
            file.length() == item.sizeBytes &&
            sha256Hex(file) == sha256.lowercase()
    }
}

/**
 * One synced pack into the store: metadata rows first
 * (one transaction), then the manifest, stale-file prune,
 * and the fetch-need scan. Returns the files still needed.
 * [source] is PHONE for a snapshot merge; the hub's
 * metadata refresh of an identical uploaded pack keeps the
 * stored source. [titleOverride] keeps a pending local
 * rename over the snapshot's title. Stored link sources
 * (Signal key, Telegram set name) survive the manifest
 * rewrite: an older peer that omits one never erases it.
 */
private suspend fun Context.upsertSyncedPack(
    dao: StickerPackDao,
    synced: SyncedStickerPack,
    source: StickerPackSource,
    titleOverride: String? = null,
): List<StickerPackFileRef> {
    val cover = synced.items.firstOrNull { it.file == synced.coverFile }?.file
        ?: synced.items.first().file
    val title = titleOverride ?: synced.title.trim()
    val storedManifest = runCatching {
        parseRelayManifest(StickerPackFiles.manifestFile(this, synced.id).readBytes())
    }.getOrNull()
    val storedSignalKey = storedManifest?.signalPackKey
    val storedTelegramSetName = validTelegramSetName(storedManifest?.telegramSetName)
    val storedRelayCatalogSlug =
        validRelayCatalogSlug(storedManifest?.relayCatalogSlug)
    dao.replacePackWithItems(
        StickerPackEntity(
            id = synced.id,
            title = title,
            author = synced.author?.trim()?.takeIf { it.isNotEmpty() },
            coverFile = cover,
            source = source.name,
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
    val dir = StickerPackFiles.packDir(this, synced.id).apply { mkdirs() }
    runCatching {
        val manifest = RelayPackManifest(
            id = synced.id,
            title = title,
            author = synced.author?.trim()?.takeIf { it.isNotEmpty() },
            cover = cover,
            stickers = synced.items.map {
                RelayPackSticker(
                    file = it.file,
                    emoji = it.emoji.trim().ifEmpty { StickerPackImporter.DEFAULT_EMOJI },
                )
            },
            // The snapshot's source wins; an older peer that
            // omits it never erases a stored one, and a
            // malformed carried name is dropped, not stored.
            signalPackKey = synced.validSignalPackKey() ?: storedSignalKey,
            telegramSetName = synced.validTelegramSetName()
                ?: storedTelegramSetName,
            relayCatalogSlug = synced.validRelayCatalogSlug()
                ?: storedRelayCatalogSlug,
        )
        StickerPackFiles.manifestFile(this, synced.id).outputStream().use {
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

/**
 * Installs a pack the hub does not hold yet, from the
 * pulled bytes. Every announced sticker must be present
 * with the claimed size + SHA-256 — the hub never installs
 * bytes the announcement did not describe.
 */
private suspend fun Context.installUploadedAbsent(
    dao: StickerPackDao,
    pack: SyncedStickerPack,
    stickerBytes: Map<String, ByteArray>,
): Boolean {
    val verified = pack.items.all { item ->
        val bytes = stickerBytes[item.file] ?: return@all false
        bytes.size.toLong() == item.sizeBytes &&
            sha256Hex(bytes) == item.sha256?.lowercase()
    }
    if (!verified || stickerBytes.keys != pack.items.map { it.file }.toSet()) {
        return false
    }
    val cover = pack.items.firstOrNull { it.file == pack.coverFile }?.file
        ?: pack.items.first().file
    val dir = StickerPackFiles.packDir(this, pack.id)
    val wrote = runCatching {
        dir.mkdirs()
        for (item in pack.items) {
            File(dir, item.file).outputStream().use {
                it.write(stickerBytes.getValue(item.file))
            }
        }
        val manifest = RelayPackManifest(
            id = pack.id,
            title = pack.title.trim(),
            author = pack.author?.trim()?.takeIf { it.isNotEmpty() },
            cover = cover,
            stickers = pack.items.map {
                RelayPackSticker(
                    file = it.file,
                    emoji = it.emoji.trim()
                        .ifEmpty { StickerPackImporter.DEFAULT_EMOJI },
                )
            },
            signalPackKey = pack.validSignalPackKey(),
            telegramSetName = pack.validTelegramSetName(),
            relayCatalogSlug = pack.validRelayCatalogSlug(),
        )
        StickerPackFiles.manifestFile(this, pack.id).outputStream().use {
            it.write(manifest.toJsonBytes())
        }
        true
    }.getOrDefault(false)
    if (!wrote) {
        runCatching { dir.deleteRecursively() }
        return false
    }
    val inserted = runCatching {
        dao.insertPackWithItems(
            StickerPackEntity(
                id = pack.id,
                title = pack.title.trim(),
                author = pack.author?.trim()?.takeIf { it.isNotEmpty() },
                coverFile = cover,
                source = StickerPackSource.RECEIVED.name,
                createdAt = pack.createdAt,
                stickerCount = pack.items.size,
            ),
            pack.items.mapIndexed { index, item ->
                StickerPackItemEntity(
                    packId = pack.id,
                    file = item.file,
                    emoji = item.emoji.trim()
                        .ifEmpty { StickerPackImporter.DEFAULT_EMOJI },
                    sortOrder = index,
                )
            },
        )
        true
    }.getOrDefault(false)
    if (!inserted) {
        runCatching { dir.deleteRecursively() }
        return false
    }
    StickerPackFiles.packsDir(this).clearTombstone(pack.id)
    StickerPackFiles.packsDir(this).clearConflict(pack.id)
    return true
}

/** [StickerPackRepositoryImpl.checkUploadedPack]'s body, on the IO dispatcher. */
private suspend fun Context.uploadStatus(
    dao: StickerPackDao,
    pack: SyncedStickerPack,
    replaceExisting: Boolean,
): StickerPackUploadStatus {
    if (!pack.isValidUploaded()) return StickerPackUploadStatus.INVALID
    val existing = dao.findPackById(pack.id) ?: return StickerPackUploadStatus.ABSENT
    return when {
        contentIdentical(dao, existing, pack) ->
            StickerPackUploadStatus.IDENTICAL
        // The user's explicit replace choice: pull the
        // files and overwrite. Without it, a conflict is
        // never overwritten.
        replaceExisting -> StickerPackUploadStatus.ABSENT
        else -> StickerPackUploadStatus.CONFLICT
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

/**
 * Tablet pack upload — whether an announced pack may be pulled
 * and installed on the hub: the snapshot validity rules, plus a
 * bounded title and a claimed size + SHA-256 for every sticker
 * within the per-file and whole-pack caps. The announcement
 * decides what the hub buffers, so the claims must be complete
 * before the first file is requested.
 */
private fun SyncedStickerPack.isValidUploaded(): Boolean =
    isValidSynced() &&
        title.trim().length <= 200 &&
        isSafePackComponent(coverFile) &&
        items.all { item ->
            item.sizeBytes in 1..StickerPackLimits.MAX_SYNCED_STICKER_BYTES &&
                item.sha256?.let { sha -> isSha256Hex(sha) } == true
        } &&
        items.sumOf { it.sizeBytes } <= StickerPackLimits.MAX_SYNCED_PACK_BYTES

/** Whether [value] is a 64-char lowercase hex SHA-256. */
private fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** SHA-256 hex of in-memory bytes (upload verification). */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/**
 * Merges the hub's snapshot order with this device's
 * local-only packs: the snapshot order stands, and each
 * local-only pack keeps the place it held in the previous
 * local order (clamped to the merged list), so a pack that
 * has not uploaded yet does not jump to the end on the first
 * snapshot after linking. Pure, unit-tested.
 */
internal fun mergeSnapshotOrder(
    previousOrder: List<String>,
    snapshotOrder: List<String>,
    localOnlyIds: Set<String>,
): List<String> {
    val merged = snapshotOrder.distinct().toMutableList()
    for ((index, id) in previousOrder.withIndex()) {
        if (id in localOnlyIds && id !in merged) {
            merged.add(minOf(index, merged.size), id)
        }
    }
    for (id in localOnlyIds.sorted()) {
        if (id !in merged) merged += id
    }
    return merged
}
