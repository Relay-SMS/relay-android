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
 * caller supplies one). A sticker that fails only on size or
 * dimensions is first normalized to the spec ([StickerImageNormalizer.normalize]:
 * scaled to 512px on its longest side, re-encoded as WebP under the
 * cap) and re-validated — only a sticker that still cannot meet the
 * spec is rejected. A pack with zero valid stickers is rejected,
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
        // Video stickers (.webm) are not supported yet: refuse the
        // pack clearly instead of silently dropping those stickers.
        if (entries.keys.any { it.substringAfterLast('.', "").lowercase() == "webm" }) {
            return AssembleResult.Rejected(InstallRejection.UNSUPPORTED_WEBM)
        }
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
        if (images.keys.any { it.substringAfterLast('.', "").lowercase() == "webm" }) {
            return AssembleResult.Rejected(InstallRejection.UNSUPPORTED_WEBM)
        }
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
        /** The hex pack key from the install link, stored for send-as-link. */
        packKeyHex: String? = null,
    ): AssembleResult {
        if (manifest.stickerIds.size > StickerPackLimits.MAX_STICKERS_PER_PACK) {
            return AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS)
        }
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
            signalPackKey = packKeyHex?.takeIf { it.isNotBlank() },
        )
        // Signal packs may contain opaque stickers (full-bleed art
        // is common there): the transparency rule applies to
        // own-image / zip imports only, never to Signal imports.
        return validateAndAssemble(relayManifest, stickerBytes, allowOpaque = true)
    }

    /** Validates every sticker's bytes, then returns the installable pack. */
    private fun validateAndAssemble(
        manifest: RelayPackManifest,
        stickerBytes: Map<String, ByteArray>,
        allowOpaque: Boolean = false,
    ): AssembleResult {
        val outcome = normalizeStickers(stickerBytes, allowOpaque)
        val normalizedBytes = when (outcome) {
            is NormalizeOutcome.Rejected -> return AssembleResult.Rejected(outcome.reason)
            is NormalizeOutcome.Ready -> outcome.bytes
        }
        val updatedManifest = manifest.copy(
            cover = manifest.cover?.let { outcome.renames[it] ?: it },
            stickers = manifest.stickers.map { it.copy(file = outcome.renames[it.file] ?: it.file) },
        )
        val packId = updatedManifest.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val pack = StickerPack(
            id = packId,
            title = updatedManifest.title.trim(),
            author = updatedManifest.author?.trim()?.takeIf { it.isNotEmpty() },
            coverFile = updatedManifest.effectiveCoverFile(),
            source = StickerPackSource.IMPORTED,
            createdAt = System.currentTimeMillis(),
            stickerCount = updatedManifest.stickers.size,
            items = updatedManifest.stickers.mapIndexed { index, sticker ->
                StickerPackItem(file = sticker.file, emoji = sticker.emoji, sortOrder = index)
            },
            signalPackKey = updatedManifest.signalPackKey,
        )
        return AssembleResult.Ready(ParsedPack(updatedManifest.copy(id = packId), normalizedBytes, pack))
    }

    /** Outcome of validating (and normalizing where needed) every sticker in a pack. */
    private sealed interface NormalizeOutcome {
        data class Ready(
            val bytes: Map<String, ByteArray>,
            val renames: Map<String, String>,
        ) : NormalizeOutcome

        data class Rejected(val reason: InstallRejection) : NormalizeOutcome
    }

    /**
     * Validates every sticker, normalizing the ones that fail only on
     * size or dimensions (a wrong-sized image is scaled + re-encoded
     * to the spec; a normalized PNG becomes a `.webp` file, tracked in
     * [NormalizeOutcome.Ready.renames] so the manifest follows). The
     * first sticker that cannot be made valid rejects the whole pack.
     */
    private fun normalizeStickers(
        stickerBytes: Map<String, ByteArray>,
        allowOpaque: Boolean,
    ): NormalizeOutcome {
        val normalizedBytes = mutableMapOf<String, ByteArray>()
        val renames = mutableMapOf<String, String>()
        val takenNames = stickerBytes.keys.toMutableSet()
        for ((file, bytes) in stickerBytes) {
            if (file.contains('/') || file.contains('\\')) {
                return NormalizeOutcome.Rejected(InstallRejection.INVALID_MANIFEST)
            }
            val rejection = normalizeOne(file, bytes, takenNames, normalizedBytes, renames, allowOpaque)
            if (rejection != null) return NormalizeOutcome.Rejected(rejection)
        }
        return NormalizeOutcome.Ready(normalizedBytes, renames)
    }

    /**
     * Validates one sticker, normalizing it when it fails only on size
     * or dimensions. Returns the rejection, or null when the sticker
     * is installable — its bytes (original or normalized) land in [out]
     * under its final file name, recorded in [renames].
     */
    private fun normalizeOne(
        file: String,
        bytes: ByteArray,
        takenNames: MutableSet<String>,
        out: MutableMap<String, ByteArray>,
        renames: MutableMap<String, String>,
        allowOpaque: Boolean,
    ): InstallRejection? {
        return when (val checked = validateStickerImage(bytes, allowOpaque)) {
            is Result.Success -> {
                if (!allowOpaque && failsTransparencyScan(bytes)) {
                    InstallRejection.NOT_TRANSPARENT
                } else {
                    out[file] = bytes
                    null
                }
            }
            is Result.Failure -> {
                val normalized = tryNormalize(bytes, checked.error)
                    ?: return checked.error.toRejection()
                when (val rechecked = validateStickerImage(normalized.bytes)) {
                    is Result.Failure -> rechecked.error.toRejection()
                    is Result.Success -> {
                        if (!allowOpaque && failsTransparencyScan(normalized.bytes)) {
                            InstallRejection.NOT_TRANSPARENT
                        } else {
                            val newFile = renamedFile(file, normalized.format, takenNames)
                            renames[file] = newFile
                            out[newFile] = normalized.bytes
                            null
                        }
                    }
                }
            }
        }
    }

    /**
     * Attempts to normalize a sticker that failed validation for size
     * or dimensions. Other failures (unsupported format, unreadable,
     * not transparent) cannot be fixed by resizing and are rejected
     * as-is. Returns null when normalization is not applicable or
     * fails — on plain JVM the Bitmap stubs always fail, so callers
     * keep the original rejection there.
     */
    private fun tryNormalize(
        bytes: ByteArray,
        error: StickerImageError,
    ): StickerImageNormalizer.NormalizedSticker? = when (error) {
        // Animated stickers never reach here out-of-spec (validation
        // reports AnimatedNeedsResize), and this guard keeps it so:
        // resizing would flatten the animation into a still.
        StickerImageError.TooLarge, StickerImageError.BadDimensions ->
            if (isAnimatedSticker(bytes)) null else StickerImageNormalizer.normalize(bytes)
        else -> null
    }

    /** True when the device pixel scan finds no transparent pixel. Null inspector = header-only. */
    private fun failsTransparencyScan(bytes: ByteArray): Boolean {
        val inspector = imageInspector ?: return false
        return !runCatching { inspector(bytes) }.getOrDefault(true)
    }

    /**
     * The file name for normalized bytes: the normalized format's
     * extension (a PNG re-encoded as WebP becomes `.webp`). Falls back
     * to the original name when the new name is already taken.
     */
    private fun renamedFile(
        file: String,
        format: StickerImageFormat,
        takenNames: MutableSet<String>,
    ): String {
        val base = file.substringBeforeLast('.', file)
        val candidate = "$base.${format.extension}"
        val renamed = if (candidate == file || candidate !in takenNames) candidate else file
        takenNames += renamed
        return renamed
    }

    /** Reads a zip fully into memory (packs are small: ≤200 × 300 KB). */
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
                signalPackKey = pack.signalPackKey,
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
    StickerImageError.AnimatedNeedsResize -> InstallRejection.ANIMATED_NEEDS_RESIZE
}
