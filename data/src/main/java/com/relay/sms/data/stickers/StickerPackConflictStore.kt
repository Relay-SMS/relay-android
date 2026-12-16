/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.content.Context
import com.relay.sms.data.local.db.dao.StickerPackDao
import com.relay.sms.data.local.db.entity.StickerPackEntity
import com.relay.sms.data.local.db.entity.StickerPackItemEntity
import com.relay.sms.domain.stickers.PendingStickerPackChanges
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.disambiguatedStickerPackTitle
import java.io.File
import java.util.UUID

/**
 * Sticker-pack conflict records and resolution execution,
 * split from [StickerPackRepositoryImpl]: the durable
 * conflict / prompted / queued-resolution plain-text
 * records beside the pack dirs, the keep-both copy, and
 * the hub-side staged replace overwrite. Nothing here
 * overwrites or discards a pack without the user's
 * explicit resolution.
 */

private const val SYNC_CONFLICTS_FILE_NAME = "sync-conflicts.txt"
private const val SYNC_CONFLICT_RESOLUTIONS_FILE_NAME =
    "sync-conflict-resolutions.txt"
private const val SYNC_CONFLICT_PROMPTED_FILE_NAME =
    "sync-conflict-prompted.txt"

internal fun File.readPendingChanges(): PendingStickerPackChanges {
    val conflicts = readConflicts()
    return PendingStickerPackChanges(
        removedPackIds = readTombstones().sorted(),
        renamedPacks = readPendingRenames(),
        packOrder = readPendingOrder(),
        activePackIds = readPendingActiveIds(this),
        conflictedPackIds = conflicts.sorted(),
        // Records for a conflict that no longer stands are
        // inert even before a merge prunes them.
        conflictResolutions = readConflictResolutions()
            .filterKeys { it in conflicts },
        promptedConflictPackIds = readPromptedConflicts()
            .filter { it in conflicts }.sorted(),
    )
}

internal fun File.conflictsFile(): File =
    File(this, SYNC_CONFLICTS_FILE_NAME)

internal fun File.readConflicts(): Set<String> = readIdList(conflictsFile()).toSet()

internal fun File.writeConflicts(ids: Set<String>) {
    writeIdList(conflictsFile(), ids.sorted())
}

internal fun File.clearConflict(id: String) {
    val current = readConflicts()
    if (id in current) writeConflicts(current - id)
    // The prompted / queued-resolution records die with
    // their conflict, so a later conflict on the same id
    // prompts afresh and no stale replace can fire.
    val prompted = readPromptedConflicts()
    if (id in prompted) writePromptedConflicts(prompted - id)
    val resolutions = readConflictResolutions()
    if (id in resolutions) writeConflictResolutions(resolutions - id)
}

internal fun File.conflictResolutionsFile(): File =
    File(this, SYNC_CONFLICT_RESOLUTIONS_FILE_NAME)

/** Queued conflict resolutions, pack id → choice (`id<TAB>name` per line). */
internal fun File.readConflictResolutions(): Map<String, StickerPackConflictResolution> = runCatching {
    conflictResolutionsFile().readLines().mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) {
            null
        } else {
            val resolution = runCatching {
                StickerPackConflictResolution.valueOf(line.substring(tab + 1))
            }.getOrNull() ?: return@mapNotNull null
            line.substring(0, tab) to resolution
        }
    }.toMap()
}.getOrDefault(emptyMap())

internal fun File.writeConflictResolutions(
    resolutions: Map<String, StickerPackConflictResolution>,
) {
    runCatching {
        if (resolutions.isEmpty()) {
            conflictResolutionsFile().delete()
        } else {
            conflictResolutionsFile().parentFile?.mkdirs()
            conflictResolutionsFile().writeText(
                resolutions.entries.sortedBy { it.key }
                    .joinToString("\n", postfix = "\n") { (id, resolution) ->
                        "$id\t${resolution.name}"
                    },
            )
        }
    }
}

internal fun File.recordConflictResolution(
    id: String,
    resolution: StickerPackConflictResolution,
) {
    writeConflictResolutions(readConflictResolutions() + (id to resolution))
}

internal fun File.promptedConflictsFile(): File =
    File(this, SYNC_CONFLICT_PROMPTED_FILE_NAME)

internal fun File.readPromptedConflicts(): Set<String> =
    readIdList(promptedConflictsFile()).toSet()

internal fun File.writePromptedConflicts(ids: Set<String>) {
    writeIdList(promptedConflictsFile(), ids.sorted())
}

/** Drops prompted / resolution records whose conflict no longer stands. */
internal fun File.pruneConflictRecords(standingConflicts: Set<String>) {
    val prompted = readPromptedConflicts()
    if (prompted.any { it !in standingConflicts }) {
        writePromptedConflicts(prompted intersect standingConflicts)
    }
    val resolutions = readConflictResolutions()
    if (resolutions.keys.any { it !in standingConflicts }) {
        writeConflictResolutions(
            resolutions.filterKeys { it in standingConflicts },
        )
    }
}

/**
 * Overwrites the hub's same-id pack with the pulled bytes —
 * only ever called for an announcement carrying the user's
 * explicit replace choice. Every announced sticker must
 * match its claimed size + SHA-256 (as
 * [installUploadedAbsent]); the new files stage in a
 * sibling dir first and swap in only once whole, so a
 * failed write leaves the hub's pack untouched. The stored
 * source stays (the pack was already the hub's). Any
 * stored link source goes with the old pack — the
 * replacement is a different pack — and the replacement's
 * own Signal key / Telegram set name, when it carries
 * one, takes its place.
 */
@Suppress("ReturnCount") // Guard clauses: every refusal leaves the hub pack untouched.
internal suspend fun Context.replaceUploadedPack(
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
    val existing = dao.findPackById(pack.id) ?: return false
    val cover = pack.items.firstOrNull { it.file == pack.coverFile }?.file
        ?: pack.items.first().file
    val packsDir = StickerPackFiles.packsDir(this)
    val staging = File(packsDir, ".replace-${pack.id}")
    val backup = File(packsDir, ".replaced-${pack.id}")
    runCatching { staging.deleteRecursively() }
    runCatching { backup.deleteRecursively() }
    val staged = runCatching {
        staging.mkdirs()
        for (item in pack.items) {
            File(staging, item.file).outputStream().use {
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
        File(staging, StickerPackLimits.MANIFEST_FILE_NAME)
            .outputStream().use { it.write(manifest.toJsonBytes()) }
        true
    }.getOrDefault(false)
    if (!staged) {
        runCatching { staging.deleteRecursively() }
        return false
    }
    val dir = StickerPackFiles.packDir(this, pack.id)
    val swapped = runCatching {
        if (dir.exists()) check(dir.renameTo(backup)) { "backup failed" }
        if (!staging.renameTo(dir)) {
            // Put the hub's pack back before answering.
            if (backup.exists()) backup.renameTo(dir)
            error("swap failed")
        }
        true
    }.getOrDefault(false)
    if (!swapped) {
        runCatching { staging.deleteRecursively() }
        return false
    }
    val replaced = runCatching {
        dao.replacePackWithItems(
            StickerPackEntity(
                id = pack.id,
                title = pack.title.trim(),
                author = pack.author?.trim()?.takeIf { it.isNotEmpty() },
                coverFile = cover,
                source = existing.source,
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
    if (!replaced) {
        // Rows failed after the file swap: restore the old
        // files so rows and files describe the same pack.
        runCatching {
            dir.deleteRecursively()
            if (backup.exists()) backup.renameTo(dir)
        }
        return false
    }
    runCatching { backup.deleteRecursively() }
    packsDir.clearTombstone(pack.id)
    packsDir.clearConflict(pack.id)
    return true
}

/**
 * Keep-both: this device's copy lands under a fresh id
 * and a disambiguated title first (files, manifest, rows),
 * and only then does the original id free up for the
 * phone's pack to mirror down. The copy is a locally
 * installed pack, so it uploads as a new pack; stored
 * link sources do not carry over (the copy is no longer
 * that Signal / Telegram / catalog pack — it sends as a file). Any
 * failure leaves the conflict
 * standing, untouched.
 */
@Suppress("ReturnCount") // Guard clauses: every refusal leaves the conflict standing.
internal suspend fun Context.keepBothConflictCopy(
    dao: StickerPackDao,
    existing: StickerPackEntity,
    readPackOrder: () -> List<String>,
    writePackOrder: (List<String>) -> Unit,
): Boolean {
    val items = dao.itemsForPack(existing.id)
    if (items.isEmpty()) return false
    val dir = StickerPackFiles.packDir(this, existing.id)
    val bytes = items.associate { item ->
        val file = File(dir, item.file)
        if (!file.isFile || file.length() == 0L) return false
        item.file to runCatching { file.readBytes() }.getOrNull()
            ?: return false
    }
    val newId = UUID.randomUUID().toString()
    val newTitle = disambiguatedStickerPackTitle(
        existing.title,
        dao.allPacks().map { it.title },
    )
    val newDir = StickerPackFiles.packDir(this, newId)
    val wrote = runCatching {
        newDir.mkdirs()
        for ((file, content) in bytes) {
            File(newDir, file).outputStream().use { it.write(content) }
        }
        // No signalPackKey / telegramSetName / relayCatalogSlug: the fresh copy
        // is not the linked pack any more.
        val manifest = RelayPackManifest(
            id = newId,
            title = newTitle,
            author = existing.author,
            cover = existing.coverFile,
            stickers = items.map {
                RelayPackSticker(file = it.file, emoji = it.emoji)
            },
        )
        StickerPackFiles.manifestFile(this, newId)
            .outputStream().use { it.write(manifest.toJsonBytes()) }
        true
    }.getOrDefault(false)
    if (!wrote) {
        runCatching { newDir.deleteRecursively() }
        return false
    }
    val inserted = runCatching {
        dao.insertPackWithItems(
            existing.copy(
                id = newId,
                title = newTitle,
                source = StickerPackSource.IMPORTED.name,
                stickerCount = items.size,
            ),
            items.map { it.copy(packId = newId) },
        )
        true
    }.getOrDefault(false)
    if (!inserted) {
        runCatching { newDir.deleteRecursively() }
        return false
    }
    // The copy stands; free the original id. The manual
    // and pending orders name the copy where the original
    // sat, so the pack keeps its place.
    dao.deletePackById(existing.id)
    runCatching { dir.deleteRecursively() }
    StickerPackFiles.packsDir(this).clearPendingRename(existing.id)
    StickerPackFiles.packsDir(this).clearConflict(existing.id)
    val order = readPackOrder()
    if (existing.id in order) {
        writePackOrder(order.map { if (it == existing.id) newId else it })
    }
    val pendingOrder = StickerPackFiles.packsDir(this).readPendingOrder()
    if (pendingOrder != null && existing.id in pendingOrder) {
        writeIdList(
            StickerPackFiles.packsDir(this).pendingOrderFile(),
            pendingOrder.map { if (it == existing.id) newId else it },
        )
    }
    return true
}
