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
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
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
 * No pack sync to linked devices in v1.
 */
@Singleton
class StickerPackRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val dao: StickerPackDao,
    private val gate: com.relay.sms.domain.stickers.StickerPackGate,
    @IoDispatcher private val io: CoroutineDispatcher,
) : StickerPackRepository {

    override fun observeAll(): Flow<List<StickerPack>> =
        combine(dao.observeAllPacks(), dao.observeAllItems()) { packs, items ->
            val byPack = items.groupBy { it.packId }
            packs.map { pack -> pack.toDomain(byPack[pack.id].orEmpty()) }
        }.flowOn(io)

    override suspend fun installedPackIds(): List<String> =
        withContext(io) { dao.allPackIds() }

    override suspend fun findById(id: String): StickerPack? = withContext(io) {
        val pack = dao.findPackById(id) ?: return@withContext null
        pack.toDomain(dao.itemsForPack(id))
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
            val full = existing.toDomain(dao.itemsForPack(existing.id))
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
        StickerPackRepository.InstallResult.Installed(pack)
    }

    override suspend fun removePack(id: String) {
        withContext(io) {
            dao.deletePackById(id)
            runCatching { StickerPackFiles.packDir(context, id).deleteRecursively() }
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
