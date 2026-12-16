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
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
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
 * Forgiving by design (Kristin 2026-12-16): nested folders,
 * duplicate basenames, JPG/GIF, opaque square art, missing or
 * foreign manifests, and individual bad files never sink a pack.
 * Statics normalize to 512px WebP under 300 KB when possible;
 * oversized APNG converts to animated WebP; animated WebP/GIF/.tgs
 * keep animation. Unreadable/unsupported/video files are skipped
 * with an import summary. Opaque art stays square — no background
 * removal is claimed. Only zero usable stickers rejects.
 *
 * A `t.me/addstickers` link downloads as a ZIP through Relay's
 * sticker proxy (app module) and lands here as [importZip] with
 * its set name; when the proxy is unavailable the UI guides the
 * user to convert the link first (z.tools / ConvertStickers.com)
 * and the converted ZIP chosen there imports the same way, set
 * name retained either way.
 */
class StickerPackImporter(
    /** Kept for caller compatibility; opaque art is now accepted. */
    @Suppress("unused")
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
    fun importZip(
        zipBytes: ByteArray,
        zipFileName: String,
        telegramSetName: String? = null,
        relayCatalogSlug: String? = null,
    ): AssembleResult {
        val entries = readZipEntries(zipBytes)
            ?: return AssembleResult.Rejected(InstallRejection.IO_ERROR)
        val manifestEntry = entries.entries
            .filter { it.key.substringAfterLast('/') == StickerPackLimits.MANIFEST_FILE_NAME }
            .minByOrNull { it.key.count { c -> c == '/' } }
        val manifest = manifestEntry?.value?.let(::parseRelayManifest)
            ?.takeIf {
                it.format == StickerPackLimits.MANIFEST_FORMAT &&
                    it.version == StickerPackLimits.MANIFEST_VERSION
            }
        if (manifest != null) {
            return importRelayZip(
                manifest,
                entries,
                zipFileName,
                telegramSetName,
                relayCatalogSlug,
            )
        }
        val foreign = manifestEntry?.value?.let(::foreignManifestTitleAuthor)
        return assembleFromImages(
            images = entries.filterKeys { it.substringAfterLast('/') != StickerPackLimits.MANIFEST_FILE_NAME },
            title = foreign?.first ?: derivedZipTitle(zipFileName),
            author = foreign?.second,
            titleIsDerived = foreign?.first == null,
            telegramSetName = telegramSetName,
            relayCatalogSlug = relayCatalogSlug,
        )
    }

    private fun foreignManifestTitleAuthor(bytes: ByteArray): Pair<String?, String?>? = runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(bytes.decodeToString())
            as? kotlinx.serialization.json.JsonObject ?: return null
        fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
        }
        val author = str("author", "creator", "artist")
        val nearShape = author != null || obj.containsKey("stickers") || obj.containsKey("cover")
        (if (nearShape) str("title", "name", "pack_name", "packName") else null) to author
    }.getOrNull()

    private fun derivedZipTitle(zipFileName: String): String =
        zipFileName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.', zipFileName).trim().ifBlank { "Stickers" }

    private fun importRelayZip(
        manifest: RelayPackManifest,
        entries: Map<String, ByteArray>,
        zipFileName: String,
        telegramSetName: String? = null,
        relayCatalogSlug: String? = null,
    ): AssembleResult {
        val titleIsDerived = manifest.title.isBlank()
        val skipped = mutableListOf<StickerImportSummary.SkippedSticker>()
        val seen = mutableSetOf<String>()
        val stickers = mutableListOf<RelayPackSticker>()
        val stickerBytes = mutableMapOf<String, ByteArray>()
        for ((index, sticker) in manifest.stickers.withIndex()) {
            if (stickers.size >= StickerPackLimits.MAX_STICKERS_PER_PACK) {
                skipped += StickerImportSummary.SkippedSticker(sticker.file, "over the 200-sticker pack limit")
                continue
            }
            val resolved = resolveEntry(sticker.file, entries)
            if (resolved == null) {
                skipped += StickerImportSummary.SkippedSticker(sticker.file, "file missing from the ZIP")
                continue
            }
            if (!seen.add(resolved.first)) {
                skipped += StickerImportSummary.SkippedSticker(sticker.file, "duplicate file")
                continue
            }
            // Stored names are generated, never paths from the ZIP.
            val ext = detectStickerFormat(resolved.second)?.extension
                ?: resolved.first.substringAfterLast('.', "webp").lowercase()
            val stored = "$index.$ext"
            stickers += RelayPackSticker(
                file = stored,
                emoji = sticker.emoji.trim().ifEmpty { DEFAULT_EMOJI },
            )
            stickerBytes[stored] = resolved.second
        }
        if (stickers.isEmpty()) return AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER)
        val coverStored = manifest.cover?.let { resolveEntry(it, entries)?.first }
            ?.let { resolved -> stickers.getOrNull(manifest.stickers.indexOfFirst {
                resolveEntry(it.file, entries)?.first == resolved
            })?.file }
        val named = manifest.copy(
            title = if (titleIsDerived) derivedZipTitle(zipFileName) else manifest.title,
            cover = coverStored ?: stickers.first().file,
            stickers = stickers,
            telegramSetName = telegramSetName ?: manifest.telegramSetName,
            // The explicit slug (the catalog install that
            // downloaded this ZIP) wins over the manifest's.
            relayCatalogSlug = relayCatalogSlug ?: manifest.relayCatalogSlug,
        )
        return validateAndAssemble(named, stickerBytes, titleIsDerived = titleIsDerived, initialSkipped = skipped)
    }

    private fun resolveEntry(name: String, entries: Map<String, ByteArray>): Pair<String, ByteArray>? {
        val clean = name.replace('\\', '/').trimStart('/')
        entries[clean]?.let { return clean to it }
        val base = clean.substringAfterLast('/')
        return entries.entries.firstOrNull { it.key.substringAfterLast('/') == base }
            ?.let { it.key to it.value }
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
        titleIsDerived: Boolean = false,
        telegramSetName: String? = null,
        relayCatalogSlug: String? = null,
    ): AssembleResult {
        val cleanTitle = title.trim().ifEmpty { "Stickers" }
        val skipped = mutableListOf<StickerImportSummary.SkippedSticker>()
        val sortedAll = images.entries
            .filter { (name, bytes) ->
                val base = name.substringAfterLast('/').substringAfterLast('\\')
                !base.startsWith(".") &&
                    (
                        base.substringAfterLast('.', "").lowercase() in
                            StickerPackLimits.SUPPORTED_EXTENSIONS ||
                            base.substringAfterLast('.', "").lowercase() == "webm" ||
                            detectStickerFormat(bytes) != null
                        )
            }
            .sortedBy { it.key.lowercase() }
        if (sortedAll.isEmpty()) return AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER)
        val sorted = sortedAll.take(StickerPackLimits.MAX_STICKERS_PER_PACK)
        sortedAll.drop(StickerPackLimits.MAX_STICKERS_PER_PACK).forEach {
            skipped += StickerImportSummary.SkippedSticker(it.key, "over the 200-sticker pack limit")
        }
        val stickerBytes = mutableMapOf<String, ByteArray>()
        val stickers = mutableListOf<RelayPackSticker>()
        var coverFile: String? = null
        for ((index, entry) in sorted.withIndex()) {
            val detected = detectStickerFormat(entry.value)
            val ext = detected?.extension
                ?: entry.key.substringAfterLast('.', "").lowercase()
            val fileName = "$index.$ext"
            stickerBytes[fileName] = entry.value
            val base = entry.key.substringAfterLast('/').substringBeforeLast('.').lowercase()
            if (coverFile == null && base in setOf("cover", "thumbnail", "icon", "pack_cover", "pack-cover")) {
                coverFile = fileName
            }
            stickers += RelayPackSticker(
                file = fileName,
                emoji = emojis[entry.key] ?: emojis[entry.key.substringAfterLast('/')] ?: DEFAULT_EMOJI,
            )
        }
        val manifest = RelayPackManifest(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            author = author?.trim()?.takeIf { it.isNotEmpty() },
            cover = coverFile ?: stickers.first().file,
            stickers = stickers,
            telegramSetName = telegramSetName,
            relayCatalogSlug = relayCatalogSlug,
        )
        return validateAndAssemble(manifest, stickerBytes, titleIsDerived = titleIsDerived, initialSkipped = skipped)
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
        val stickers = mutableListOf<RelayPackSticker>()
        val stickerBytes = mutableMapOf<String, ByteArray>()
        for (id in manifest.stickerIds.take(StickerPackLimits.MAX_STICKERS_PER_PACK)) {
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
        allowOpaque: Boolean = true,
        titleIsDerived: Boolean = false,
        initialSkipped: List<StickerImportSummary.SkippedSticker> = emptyList(),
    ): AssembleResult {
        val outcome = normalizeStickers(stickerBytes, manifest.stickers.map { it.file })
        val keptStickers = manifest.stickers.filter { it.file in outcome.renames }
            .map { it.copy(file = outcome.renames.getValue(it.file)) }
        if (keptStickers.isEmpty()) {
            val onlyWebm = outcome.skipped.isNotEmpty() && outcome.skipped.all { it.reason.contains("video") }
            return AssembleResult.Rejected(
                if (onlyWebm) InstallRejection.UNSUPPORTED_WEBM else InstallRejection.NO_VALID_STICKER,
            )
        }
        val cover = manifest.cover?.let { outcome.renames[it] }
            ?.takeIf { c -> keptStickers.any { it.file == c } }
            ?: keptStickers.first().file
        val updatedManifest = manifest.copy(
            cover = cover,
            stickers = keptStickers,
            telegramSetName = validTelegramSetName(manifest.telegramSetName),
            relayCatalogSlug = validRelayCatalogSlug(manifest.relayCatalogSlug),
        )
        val packId = updatedManifest.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val pack = StickerPack(
            id = packId,
            title = updatedManifest.title.trim(),
            author = updatedManifest.author?.trim()?.takeIf { it.isNotEmpty() },
            coverFile = cover,
            source = StickerPackSource.IMPORTED,
            createdAt = System.currentTimeMillis(),
            stickerCount = keptStickers.size,
            items = keptStickers.mapIndexed { index, sticker ->
                StickerPackItem(file = sticker.file, emoji = sticker.emoji, sortOrder = index)
            },
            signalPackKey = updatedManifest.signalPackKey,
            telegramSetName = updatedManifest.telegramSetName,
            relayCatalogSlug = updatedManifest.relayCatalogSlug,
        )
        return AssembleResult.Ready(
            ParsedPack(
                updatedManifest.copy(id = packId),
                outcome.bytes,
                pack,
                titleIsDerived = titleIsDerived,
                importSummary = StickerImportSummary(
                    kept = keptStickers.size,
                    converted = outcome.converted,
                    skipped = initialSkipped + outcome.skipped,
                ),
            ),
        )
    }

    private data class NormalizeOutcome(
        val bytes: Map<String, ByteArray>,
        val renames: Map<String, String>,
        val skipped: List<StickerImportSummary.SkippedSticker>,
        val converted: Int,
    )

    private fun normalizeStickers(
        stickerBytes: Map<String, ByteArray>,
        orderedFiles: List<String>,
    ): NormalizeOutcome {
        val out = mutableMapOf<String, ByteArray>()
        val renames = mutableMapOf<String, String>()
        val skipped = mutableListOf<StickerImportSummary.SkippedSticker>()
        val taken = mutableSetOf<String>()
        var converted = 0
        for (file in orderedFiles) {
            val bytes = stickerBytes[file] ?: continue
            val ext = file.substringAfterLast('.', "").lowercase()
            if (ext == "webm") {
                skipped += StickerImportSummary.SkippedSticker(file, "video stickers aren't supported yet")
                continue
            }
            val format = detectStickerFormat(bytes)
            if (format == null) {
                skipped += StickerImportSummary.SkippedSticker(file, "unsupported or unreadable image")
                continue
            }
            val dims = stickerDimensions(bytes, format)
            if (dims == null || dims.first <= 0 || dims.second <= 0) {
                skipped += StickerImportSummary.SkippedSticker(file, "unreadable image")
                continue
            }
            // Opaque art is accepted as a square sticker; Relay does
            // not claim to remove backgrounds. JPG/static GIF and
            // out-of-spec statics convert to WebP on device.
            val normalized = normalizeStaticIfOutOfSpec(bytes) ?: normalizeApngIfOutOfSpec(bytes)
            val usable = normalized != null &&
                validateStickerImage(normalized.bytes, allowOpaque = true) is Result.Success
            if (normalized != null && usable) {
                val newFile = renamedFile(file, normalized.format, taken)
                renames[file] = newFile
                out[newFile] = normalized.bytes
                converted++
            } else {
                val kept = uniqueName(file, taken)
                renames[file] = kept
                out[kept] = bytes
            }
        }
        return NormalizeOutcome(out, renames, skipped, converted)
    }

    private fun uniqueName(file: String, taken: MutableSet<String>): String {
        if (taken.add(file)) return file
        val stem = file.substringBeforeLast('.', file)
        val ext = file.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = if (ext.isEmpty()) "$stem-$n" else "$stem-$n.$ext"
            if (taken.add(candidate)) return candidate
            n++
        }
    }

    private fun normalizeStaticIfOutOfSpec(
        bytes: ByteArray,
    ): StickerImageNormalizer.NormalizedSticker? {
        if (isAnimatedSticker(bytes)) return null
        val format = detectStickerFormat(bytes) ?: return null
        if (format == StickerImageFormat.TGS) return null
        val dimensions = stickerDimensions(bytes, format)
        val outOfSpec = format == StickerImageFormat.JPEG ||
            format == StickerImageFormat.GIF ||
            bytes.size.toLong() > StickerPackLimits.MAX_STICKER_BYTES ||
            dimensions == null ||
            maxOf(dimensions.first, dimensions.second) != StickerPackLimits.STICKER_SIDE_PX
        return if (outOfSpec) StickerImageNormalizer.normalize(bytes) else null
    }

    private fun normalizeApngIfOutOfSpec(
        bytes: ByteArray,
    ): StickerImageNormalizer.NormalizedSticker? {
        if (!isApng(bytes)) return null
        val dimensions = stickerDimensions(bytes, StickerImageFormat.PNG) ?: return null
        val outOfSpec = bytes.size.toLong() > StickerPackLimits.MAX_STICKER_BYTES ||
            maxOf(dimensions.first, dimensions.second) > StickerPackLimits.STICKER_SIDE_PX
        return if (outOfSpec) ApngStickerNormalizer.normalize(bytes) else null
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
        return uniqueName("$base.${format.extension}", takenNames)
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
        val entries = linkedMapOf<String, ByteArray>()
        var entryCount = 0
        var total = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > StickerPackLimits.MAX_ZIP_ENTRIES) return null
                val clean = entry.name.replace('\\', '/').trimStart('/')
                    .split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
                    .joinToString("/")
                if (!entry.isDirectory && clean.isNotEmpty() && isStickerZipEntry(clean) && clean !in entries) {
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    var entryTotal = 0L
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        entryTotal += read
                        total += read
                        if (entryTotal > StickerPackLimits.MAX_ZIP_ENTRY_BYTES ||
                            total > StickerPackLimits.MAX_ZIP_TOTAL_BYTES
                        ) return null
                        out.write(buffer, 0, read)
                    }
                    entries[clean] = out.toByteArray()
                } else {
                    // Drain skipped entries with the same total cap so a
                    // bomb hidden in a readme still cannot balloon.
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > StickerPackLimits.MAX_ZIP_TOTAL_BYTES) return null
                    }
                }
                entry = zip.nextEntry
            }
        }
        entries
    }.getOrNull()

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
        private val RASTER_FORMATS = setOf(
            StickerImageFormat.WEBP, StickerImageFormat.PNG,
            StickerImageFormat.JPEG, StickerImageFormat.GIF,
        )

        /** Builds a Relay `.zip` (manifest + sticker files) for export/share. */
        fun buildExportZip(pack: StickerPack, stickerBytes: Map<String, ByteArray>): ByteArray {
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

