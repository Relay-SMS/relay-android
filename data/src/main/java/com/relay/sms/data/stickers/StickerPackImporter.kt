/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.domain.repository.StickerPackRepository.InstallRejection
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Round A — the three import paths, plus export. All three funnel
 * into one [ParsedPack] that the repository installs (gate + dedup +
 * Room + files, in that order):
 *
 * 1. A `.zip` file: a Relay pack zip (has `manifest.json`) installs
 *    from the manifest; a Signal pack zip (has a Signal manifest
 *    shape — no `manifest.json`, files named by sticker id) installs
 *    from the files with a generated title; a zip of bare sticker
 *    images assembles a pack (title from the zip file name, one
 *    emoji slot per image, default 😀).
 * 2. A `signal.art` / `sgnl://` link: the app module downloads the
 *    encrypted manifest + stickers from Signal's CDN
 *    ([com.relay.sms.stickers.SignalStickerPackDownloader]) and hands
 *    the decrypted bytes here as an assembled pack.
 * 3. Individual images: assembled into a pack the same way as a
 *    bare-image zip (title supplied by the UI, default 😀 per image,
 *    tappable to change before installing).
 *
 * Every sticker is validated before ANY file is written: format,
 * ≤300 KB, one side exactly 512px, transparent background (header
 * check here + the device pixel scan via [imageInspector] when the
 * caller supplies one). A pack with zero valid stickers is rejected,
 * never installed half-empty.
 *
 * A `t.me/addstickers` link is NOT an import path (see
 * [classifyPackLink]): the UI guides the user to convert it first
 * (z.tools / ConvertStickers.com) and import the resulting ZIP.
 */
class StickerPackImporter(
    /**
     * Device-side transparency scan (Bitmap pixel scan, app module):
     * true when at least one pixel is not fully opaque. Null =
     * header-only check (plain-JVM tests). A file failing the scan
     * is rejected as NOT_TRANSPARENT — the desktop blue-background
     * regression must be caught here, not in a thread.
     */
    private val imageInspector: ((bytes: ByteArray) -> Boolean)? = null,
) {

    /** Outcome of assembling a pack from raw inputs (before install). */
    sealed interface AssembleResult {
        data class Ready(val pack: ParsedPack) : AssembleResult
        data class Rejected(val reason: InstallRejection) : AssembleResult
    }

    /**
     * Imports a `.zip`'s bytes. [zipFileName] (e.g. `cats.zip`) is the
     * fallback title when the zip carries no manifest.
     */
    fun importZip(zipBytes: ByteArray, zipFileName: String): AssembleResult {
        val entries = readZipEntries(zipBytes) ?: return AssembleResult.Rejected(InstallRejection.IO_ERROR)
        val manifestBytes = entries[StickerPackLimits.MANIFEST_FILE_NAME]
        if (manifestBytes != null) return importRelayZip(manifestBytes, entries)
        return assembleFromImages(
            images = entries.filterKeys { it != StickerPackLimits.MANIFEST_FILE_NAME },
            title = zipFileName.substringAfterLast('/').substringAfterLast('\\')
                .substringBeforeLast('.', zipFileName).ifBlank { "Stickers" },
            author = null,
        )
    }

    /** Imports a Relay pack zip from its manifest + entries. */
    private fun importRelayZip(manifestBytes: ByteArray, entries: Map<String, ByteArray>): AssembleResult {
        val manifest = parseRelayManifest(manifestBytes)
            ?: return AssembleResult.Rejected(InstallRejection.INVALID_MANIFEST)
        val structural = validateParsedPack(manifest, entries.keys)
        if (structural != null) return AssembleResult.Rejected(structural.toRejection())
        val stickerBytes = manifest.stickers.associate { it.file to entries.getValue(it.file) }
        return validateAndAssemble(manifest, stickerBytes)
    }

    /**
     * Assembles a pack from loose images (bare-image zip, or images
     * picked one by one). [emojis] maps file name → emoji; missing
     * entries default to 😀. Files are renamed to `0.webp`, `1.png`,
     * … in pick order so the pack dir never carries a hostile or
     * colliding file name.
     */
    fun assembleFromImages(
        images: Map<String, ByteArray>,
        title: String,
        author: String?,
        emojis: Map<String, String> = emptyMap(),
    ): AssembleResult {
        val cleanTitle = title.trim().ifEmpty { "Stickers" }
        val sorted = images.entries
            .filter { (name, _) ->
                name.substringAfterLast('.', "").lowercase() in StickerPackLimits.SUPPORTED_EXTENSIONS
            }
            .sortedBy { it.key }
        if (sorted.isEmpty()) return AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER)
        if (sorted.size > StickerPackLimits.MAX_STICKERS_PER_PACK) {
            return AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS)
        }
        val stickerBytes = mutableMapOf<String, ByteArray>()
        val stickers = mutableListOf<RelayPackSticker>()
        for ((index, entry) in sorted.withIndex()) {
            val ext = entry.key.substringAfterLast('.', "").lowercase()
            val fileName = "$index.$ext"
            stickerBytes[fileName] = entry.value
            stickers += RelayPackSticker(file = fileName, emoji = emojis[entry.key] ?: DEFAULT_EMOJI)
        }
        val manifest = RelayPackManifest(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            author = author?.trim()?.takeIf { it.isNotEmpty() },
            cover = stickers.first().file,
            stickers = stickers,
        )
        return validateAndAssemble(manifest, stickerBytes)
    }

    /**
     * Assembles a pack downloaded from Signal's CDN: the decrypted
     * manifest (title/author/cover/emoji map) + the decrypted sticker
     * bytes keyed by sticker id. The pack id is the Signal `pack_id`
     * (hex, NOT a UUID) — dedup still works on it, and re-installing
     * the same link reports "already installed".
     */
    fun assembleFromSignal(
        packId: String,
        manifest: SignalStickerCrypto.SignalManifest,
        stickerBytesById: Map<Int, ByteArray>,
    ): AssembleResult {
        val stickers = mutableListOf<RelayPackSticker>()
        val stickerBytes = mutableMapOf<String, ByteArray>()
        for (id in manifest.stickerIds) {
            val bytes = stickerBytesById[id]
            val format = bytes?.let(::detectStickerFormat)
            if (bytes != null && format != null) {
                val fileName = "$id.${format.extension}"
                stickerBytes[fileName] = bytes
                stickers += RelayPackSticker(
                    file = fileName,
                    emoji = manifest.emojiById[id]?.takeIf { it.isNotBlank() } ?: DEFAULT_EMOJI,
                )
            }
        }
        if (stickers.isEmpty()) return AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER)
        if (stickers.size > StickerPackLimits.MAX_STICKERS_PER_PACK) {
            return AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS)
        }
        val coverFile = manifest.coverId?.let { coverId ->
            stickerBytesById[coverId]?.let { bytes ->
                detectStickerFormat(bytes)?.let { format -> "$coverId.${format.extension}" }
            }
        }?.takeIf { it in stickerBytes } ?: stickers.first().file
        val relayManifest = RelayPackManifest(
            id = packId,
            title = manifest.title,
            author = manifest.author,
            cover = coverFile,
            stickers = stickers,
        )
        return validateAndAssemble(relayManifest, stickerBytes)
    }

    /** Validates every sticker's bytes, then returns the installable pack. */
    private fun validateAndAssemble(
        manifest: RelayPackManifest,
        stickerBytes: Map<String, ByteArray>,
    ): AssembleResult {
        for ((file, bytes) in stickerBytes) {
            when (val checked = validateStickerImage(bytes)) {
                is Result.Failure -> return AssembleResult.Rejected(checked.error.toRejection())
                is Result.Success -> {
                    val inspector = imageInspector
                    if (inspector != null && !runCatching { inspector(bytes) }.getOrDefault(true)) {
                        return AssembleResult.Rejected(InstallRejection.NOT_TRANSPARENT)
                    }
                }
            }
            if (file.contains('/') || file.contains('\\')) {
                return AssembleResult.Rejected(InstallRejection.INVALID_MANIFEST)
            }
        }
        val packId = manifest.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val pack = StickerPack(
            id = packId,
            title = manifest.title.trim(),
            author = manifest.author?.trim()?.takeIf { it.isNotEmpty() },
            coverFile = manifest.effectiveCoverFile(),
            source = StickerPackSource.IMPORTED,
            createdAt = System.currentTimeMillis(),
            stickerCount = manifest.stickers.size,
            items = manifest.stickers.mapIndexed { index, sticker ->
                StickerPackItem(file = sticker.file, emoji = sticker.emoji, sortOrder = index)
            },
        )
        return AssembleResult.Ready(ParsedPack(manifest.copy(id = packId), stickerBytes, pack))
    }

    /** Reads a zip fully into memory (packs are small: ≤120 × 300 KB). */
    private fun readZipEntries(zipBytes: ByteArray): Map<String, ByteArray>? = runCatching {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                    if (name.isNotEmpty() && name !in entries) {
                        entries[name] = zip.readBytes()
                    }
                }
                entry = zip.nextEntry
            }
        }
        entries
    }.getOrNull()

    companion object {
        /** The emoji slot default for an assembled pack. */
        const val DEFAULT_EMOJI = "😀"

        /** Builds a Relay `.zip` (manifest + sticker files) for export/share. */
        fun buildExportZip(pack: StickerPack, stickerBytes: Map<String, ByteArray>): ByteArray {
            val manifest = RelayPackManifest(
                id = pack.id,
                title = pack.title,
                author = pack.author,
                cover = pack.coverFile,
                stickers = pack.items.map { RelayPackSticker(file = it.file, emoji = it.emoji) },
            )
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(StickerPackLimits.MANIFEST_FILE_NAME))
                zip.write(manifest.toJsonBytes())
                zip.closeEntry()
                for (item in pack.items) {
                    val bytes = stickerBytes[item.file] ?: continue
                    zip.putNextEntry(ZipEntry(item.file))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }
    }
}

private fun PackValidationError.toRejection(): InstallRejection = when (this) {
    PackValidationError.InvalidFormat -> InstallRejection.INVALID_MANIFEST
    PackValidationError.UnsupportedVersion -> InstallRejection.INVALID_MANIFEST
    PackValidationError.MissingTitle -> InstallRejection.INVALID_MANIFEST
    PackValidationError.EmptyPack -> InstallRejection.EMPTY_PACK
    PackValidationError.TooManyStickers -> InstallRejection.TOO_MANY_STICKERS
    is PackValidationError.UnknownStickerFile -> InstallRejection.INVALID_MANIFEST
    is PackValidationError.DuplicateFile -> InstallRejection.INVALID_MANIFEST
    is PackValidationError.BadEmoji -> InstallRejection.INVALID_MANIFEST
}

private fun StickerImageError.toRejection(): InstallRejection = when (this) {
    StickerImageError.UnsupportedFormat -> InstallRejection.UNSUPPORTED_FORMAT
    StickerImageError.TooLarge -> InstallRejection.STICKER_TOO_LARGE
    StickerImageError.BadDimensions -> InstallRejection.BAD_DIMENSIONS
    StickerImageError.NotTransparent -> InstallRejection.NOT_TRANSPARENT
    StickerImageError.Unreadable -> InstallRejection.UNSUPPORTED_FORMAT
}
