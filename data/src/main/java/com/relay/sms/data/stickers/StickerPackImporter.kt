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
 * readable dimensions, transparent background (header check here +
 * the device pixel scan via [imageInspector] when the caller
 * supplies one). Size and dimensions never reject a pack: an
 * animated sticker of any size imports as-is (resizing would
 * flatten it), and a static sticker that is out of spec is
 * normalized to the spec when possible
 * ([StickerImageNormalizer.normalize]: scaled to 512px on its
 * longest side, re-encoded as WebP under the cap) and imported
 * as-is when normalization cannot run or fails. Only a genuinely
 * unreadable / unsupported / opaque (non-Signal) sticker rejects.
 * A pack with zero valid stickers is rejected, never installed
 * half-empty.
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
     * fallback title when the zip carries no manifest. Non-image
     * entries (`readme.txt`, `LICENSE`, `.DS_Store`, `__MACOSX/…`
     * resource forks, …) are ignored silently — never read, never
     * an error — and the images import without them. A zip with no
     * usable sticker at all is [InstallRejection.NO_VALID_STICKER],
     * never an empty pack.
     */
    fun importZip(zipBytes: ByteArray, zipFileName: String): AssembleResult {
        val entries = readZipEntries(zipBytes) ?: return AssembleResult.Rejected(InstallRejection.IO_ERROR)
        // Video stickers (.webm) are not supported yet: refuse the
        // pack clearly instead of silently dropping those stickers.
        if (entries.keys.any { it.substringAfterLast('.', "").lowercase() == "webm" }) {
            return AssembleResult.Rejected(InstallRejection.UNSUPPORTED_WEBM)
        }
        // Only a manifest in Relay's own format steers the import.
        // A foreign pack's manifest.json is just another non-image
        // auxiliary file: ignore it and assemble from the images.
        val manifest = entries[StickerPackLimits.MANIFEST_FILE_NAME]
            ?.let(::parseRelayManifest)
            ?.takeIf { it.format == StickerPackLimits.MANIFEST_FORMAT }
        if (manifest != null) return importRelayZip(manifest, entries, zipFileName)
        // No name in the pack: the title is derived from the zip
        // file name and flagged, so the import UI can offer it in
        // an editable name field before installing.
        return assembleFromImages(
            images = entries.filterKeys { it != StickerPackLimits.MANIFEST_FILE_NAME },
            title = derivedZipTitle(zipFileName),
            author = null,
            titleIsDerived = true,
        )
    }

    /** The fallback title for a nameless zip: its file name without the extension. */
    private fun derivedZipTitle(zipFileName: String): String =
        zipFileName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.', zipFileName).trim().ifBlank { "Stickers" }

    /** Imports a Relay pack zip from its manifest + entries. */
    private fun importRelayZip(
        manifest: RelayPackManifest,
        entries: Map<String, ByteArray>,
        zipFileName: String,
    ): AssembleResult {
        // A manifest with a blank title is a nameless pack, not a
        // broken one: derive the title from the zip file name and
        // flag it for the import UI's name field.
        val titleIsDerived = manifest.title.isBlank()
        val named = if (titleIsDerived) {
            manifest.copy(title = derivedZipTitle(zipFileName))
        } else {
            manifest
        }
        val structural = validateParsedPack(named, entries.keys)
        if (structural != null) return AssembleResult.Rejected(structural.toRejection())
        val stickerBytes = named.stickers.associate { it.file to entries.getValue(it.file) }
        return validateAndAssemble(named, stickerBytes, titleIsDerived = titleIsDerived)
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
        /** True when [title] was derived (nameless zip), not chosen — see [ParsedPack.titleIsDerived]. */
        titleIsDerived: Boolean = false,
    ): AssembleResult {
        if (images.keys.any { it.substringAfterLast('.', "").lowercase() == "webm" }) {
            return AssembleResult.Rejected(InstallRejection.UNSUPPORTED_WEBM)
        }
        val cleanTitle = title.trim().ifEmpty { "Stickers" }
        // Non-image files are ignored silently (a zip's readme.txt,
        // a stray .DS_Store): only sticker-extension files and files
        // whose bytes are a WebP/PNG image (extensionless Signal-zip
        // stickers, a misnamed file) take part. `.tgs` is extension-
        // only — its gzip magic would also match any .gz archive.
        val sorted = images.entries
            .filter { (name, bytes) ->
                val base = name.substringAfterLast('/').substringAfterLast('\\')
                !base.startsWith(".") &&
                    (
                        base.substringAfterLast('.', "").lowercase() in
                            StickerPackLimits.SUPPORTED_EXTENSIONS ||
                            detectStickerFormat(bytes) in RASTER_FORMATS
                        )
            }
            .sortedBy { it.key }
        if (sorted.isEmpty()) return AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER)
        if (sorted.size > StickerPackLimits.MAX_STICKERS_PER_PACK) {
            return AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS)
        }
        val stickerBytes = mutableMapOf<String, ByteArray>()
        val stickers = mutableListOf<RelayPackSticker>()
        for ((index, entry) in sorted.withIndex()) {
            // The stored extension follows the bytes for rasters, so
            // an extensionless or misnamed image is filed correctly.
            val detected = detectStickerFormat(entry.value)?.takeIf { it in RASTER_FORMATS }
            val ext = detected?.extension
                ?: entry.key.substringAfterLast('.', "").lowercase()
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
        return validateAndAssemble(manifest, stickerBytes, titleIsDerived = titleIsDerived)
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
        // A Signal manifest with a blank title is a nameless pack:
        // flag the generic fallback so the import UI offers its
        // name field instead of silently installing "Stickers".
        val titleIsDerived = manifest.title.isBlank()
        val relayManifest = RelayPackManifest(
            id = packId,
            title = manifest.title.trim().ifEmpty { "Stickers" },
            author = manifest.author,
            cover = coverFile,
            stickers = stickers,
            signalPackKey = packKeyHex?.takeIf { it.isNotBlank() },
        )
        // Signal packs may contain opaque stickers (full-bleed art
        // is common there): the transparency rule applies to
        // own-image / zip imports only, never to Signal imports.
        return validateAndAssemble(
            relayManifest,
            stickerBytes,
            allowOpaque = true,
            titleIsDerived = titleIsDerived,
        )
    }

    /** Validates every sticker's bytes, then returns the installable pack. */
    private fun validateAndAssemble(
        manifest: RelayPackManifest,
        stickerBytes: Map<String, ByteArray>,
        allowOpaque: Boolean = false,
        titleIsDerived: Boolean = false,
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
        return AssembleResult.Ready(
            ParsedPack(
                updatedManifest.copy(id = packId),
                normalizedBytes,
                pack,
                titleIsDerived = titleIsDerived,
            ),
        )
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
     * Validates every sticker, normalizing static ones that are out
     * of spec on size or dimensions (scaled + re-encoded to the
     * spec; a normalized PNG becomes a `.webp` file, tracked in
     * [NormalizeOutcome.Ready.renames] so the manifest follows).
     * Animated stickers and statics that cannot be normalized are
     * kept as-is. The first genuinely invalid sticker rejects the
     * whole pack.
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
     * Validates one sticker. A static sticker out of spec on size
     * or dimensions is normalized when possible; an animated one
     * (any size) and a static one normalization cannot fix are
     * kept exactly as supplied — never flattened, never refused
     * for size. Returns the rejection, or null when the sticker
     * is installable — its bytes (original or normalized) land in
     * [out] under its final file name, recorded in [renames].
     */
    private fun normalizeOne(
        file: String,
        bytes: ByteArray,
        takenNames: MutableSet<String>,
        out: MutableMap<String, ByteArray>,
        renames: MutableMap<String, String>,
        allowOpaque: Boolean,
    ): InstallRejection? {
        val checked = validateStickerImage(bytes, allowOpaque)
        if (checked is Result.Failure) return checked.error.toRejection()
        if (!allowOpaque && failsTransparencyScan(bytes)) {
            return InstallRejection.NOT_TRANSPARENT
        }
        val normalized = normalizeStaticIfOutOfSpec(bytes)
        // The normalized bytes must still validate and keep a
        // transparent pixel; if either check fails the original
        // imports as-is instead of the pack being refused.
        val usable = normalized != null &&
            validateStickerImage(normalized.bytes) is Result.Success &&
            (allowOpaque || !failsTransparencyScan(normalized.bytes))
        if (normalized == null || !usable) {
            out[file] = bytes
            return null
        }
        val newFile = renamedFile(file, normalized.format, takenNames)
        renames[file] = newFile
        out[newFile] = normalized.bytes
        return null
    }

    /**
     * Normalizes a STATIC sticker that is out of spec (longest
     * side not 512px, or over the byte cap). Returns null — keep
     * the original bytes — for an in-spec sticker, for any
     * animated sticker (resizing would flatten it; animated
     * stickers import as-is at any size), and when normalization
     * fails (on plain JVM the Bitmap stubs always fail).
     */
    private fun normalizeStaticIfOutOfSpec(
        bytes: ByteArray,
    ): StickerImageNormalizer.NormalizedSticker? {
        if (isAnimatedSticker(bytes)) return null
        val format = detectStickerFormat(bytes) ?: return null
        val dimensions = stickerDimensions(bytes, format)
        val outOfSpec = bytes.size.toLong() > StickerPackLimits.MAX_STICKER_BYTES ||
            dimensions == null ||
            maxOf(dimensions.first, dimensions.second) != StickerPackLimits.STICKER_SIDE_PX
        return if (outOfSpec) StickerImageNormalizer.normalize(bytes) else null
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

    /**
     * Reads a zip's sticker entries into memory (packs are small:
     * ≤200 × 300 KB). Non-image entries are skipped unread — a
     * `readme.txt` or `LICENSE` can never fail or bloat the import —
     * as are `__MACOSX/…` resource forks and other dotfiles (a
     * `._cat.webp` fork carries a sticker extension but no image).
     * Kept: the manifest, sticker-extension files, `.webm` (so the
     * caller can refuse it clearly), and extensionless files (a
     * Signal zip names stickers by id; [assembleFromImages] then
     * keeps only the ones whose bytes are an image).
     */
    private fun readZipEntries(zipBytes: ByteArray): Map<String, ByteArray>? = runCatching {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && isStickerZipEntry(entry.name)) {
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

    /** Whether a zip entry could be a sticker (or the manifest) — see [readZipEntries]. */
    private fun isStickerZipEntry(entryName: String): Boolean {
        if (entryName.split('/', '\\').any { it == "__MACOSX" }) return false
        val base = entryName.substringAfterLast('/').substringAfterLast('\\')
        if (base.isEmpty() || base.startsWith(".")) return false
        if (base == StickerPackLimits.MANIFEST_FILE_NAME) return true
        val ext = base.substringAfterLast('.', "").lowercase()
        return ext.isEmpty() || ext == "webm" || ext in StickerPackLimits.SUPPORTED_EXTENSIONS
    }

    companion object {
        /** The emoji slot default for an assembled pack. */
        const val DEFAULT_EMOJI = "😀"

        /** Raster formats recognised by content alone (see [assembleFromImages]). */
        private val RASTER_FORMATS = setOf(StickerImageFormat.WEBP, StickerImageFormat.PNG)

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
    StickerImageError.NotTransparent -> InstallRejection.NOT_TRANSPARENT
    StickerImageError.Unreadable -> InstallRejection.UNSUPPORTED_FORMAT
}
