/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipInputStream

/**
 * The built-in Relay Mix artwork (Kristin 2026-12-21): the flat
 * 96-sticker WebP pack, replacing the old 38 Twemoji graphics.
 * The pack ships in the app as one base64-encoded ZIP asset
 * ([ASSET_PATH]) — the same ZIP the catalog serves, with only
 * the manifest description's count updated — and is extracted
 * lazily, the first time the pack is actually visible (picker
 * grid, manage row, pack view) or a sticker is sent, into
 * `filesDir/sticker_packs/builtin-relay-mix-v2/`. That dir
 * shape is deliberate: the synthetic pack below carries that
 * id, so the existing custom-pack rendering, tap-send (plain
 * MMS PNG conversion/downscale, E2E original WebP, notes) and
 * chunked paths resolve its files exactly like a downloaded
 * pack's, with no second send path. It is still NOT a Room
 * pack: installed state, order, the Free count, Discover
 * reinstall and shadowing by a real downloaded Relay Mix all
 * stay with [BuiltinStickerPackStore] and the synthetic
 * section/row handling. A removed Relay Mix extracts nothing;
 * a real Relay Mix file pack shadows it and it stays hidden.
 *
 * Extraction is verified and atomic: the decoded ZIP must
 * match [ZIP_SHA256] and [ZIP_SIZE_BYTES], the manifest must
 * describe exactly this pack (title, author, cover, 96 items
 * `1.webp`..`96.webp`, every emoji [BUILTIN_RELAY_MIX_EMOJI]),
 * and every entry must be one of those expected names (no
 * paths, no extras, no duplicates). Files land in a staging
 * sibling dir with the version marker written last, then the
 * staging dir is renamed into place, so a killed extraction
 * never leaves a half pack behind. The marker records the
 * ZIP digest; a later launch trusts the extracted dir only
 * while the marker matches and all 96 files are present.
 */

/** Synthetic pack id; also the extracted dir name under `sticker_packs/`. */
internal const val BUILTIN_RELAY_MIX_PACK_ID = "builtin-relay-mix-v2"

/** Stickers in the built-in pack. */
internal const val BUILTIN_RELAY_MIX_STICKER_COUNT = 96

/** Cover sticker file inside the pack. */
internal const val BUILTIN_RELAY_MIX_COVER_FILE = "1.webp"

/** The emoji every Relay Mix sticker is mapped to. */
internal const val BUILTIN_RELAY_MIX_EMOJI = "😀"

private const val ASSET_PATH = "relay-mix/relay-mix.zip.b64"
private const val ZIP_SIZE_BYTES = 3_219_634
private const val ZIP_SHA256 =
    "91921b1ad40a5e2187660948be38f780d3a84e6f1ed2f642538d9b62ec226c06"
private const val MARKER_FILE_NAME = ".relay-mix-v2-complete"
private const val MANIFEST_FILE_NAME = "manifest.json"

/** One extracted sticker: its pack file name, emoji and artwork file. */
internal data class BuiltinRelayMixItem(
    val file: String,
    val emoji: String,
    val sortOrder: Int,
    val artworkFile: File,
) {
    /** The same sticker as a pack item, for the custom-pack paths. */
    fun toPackItem(): StickerPackItem =
        StickerPackItem(file = file, emoji = emoji, sortOrder = sortOrder)
}

/** The extracted pack: its dir, cover file and 96 items in pack order. */
internal data class BuiltinRelayMixArtwork(
    val dir: File,
    val coverFile: File,
    val items: List<BuiltinRelayMixItem>,
)

/** The 96 pack items in order, known before extraction (names are fixed). */
internal fun builtinRelayMixPackItems(): List<StickerPackItem> =
    (1..BUILTIN_RELAY_MIX_STICKER_COUNT).map { index ->
        StickerPackItem(
            file = "$index.webp",
            emoji = BUILTIN_RELAY_MIX_EMOJI,
            sortOrder = index - 1,
        )
    }

/**
 * The built-in pack as a synthetic [StickerPack]: the slug
 * makes Send/Share go out as the one catalog link, and the 96
 * items + synthetic id let the custom-pack file paths resolve
 * the extracted artwork. Never stored, never synced as a pack.
 */
internal fun builtinRelayMixPack(title: String = RELAY_MIX_TITLE): StickerPack =
    StickerPack(
        id = BUILTIN_RELAY_MIX_PACK_ID,
        title = title,
        author = "Relay",
        coverFile = BUILTIN_RELAY_MIX_COVER_FILE,
        source = StickerPackSource.BUILTIN,
        createdAt = 0,
        stickerCount = BUILTIN_RELAY_MIX_STICKER_COUNT,
        items = builtinRelayMixPackItems(),
        relayCatalogSlug = RELAY_MIX_SLUG,
    )

/**
 * Picker search for the built-in section: every sticker maps
 * to the same emoji, so a query either matches the pack as a
 * whole (its title, the emoji, or the emoji's keywords) and
 * shows all 96, or matches nothing. Pure, unit-tested.
 */
internal fun builtinRelayMixMatchesQuery(query: String): Boolean {
    val trimmed = query.trim().lowercase()
    if (trimmed.isEmpty()) return true
    if (BUILTIN_RELAY_MIX_EMOJI in trimmed) return true
    val haystack = "relay mix smile happy grin"
    return trimmed.split(Regex("\\s+")).all { word -> word in haystack }
}

/**
 * Loads the built-in artwork, extracting it on first use.
 * One process-wide result: the picker, manage screen and pack
 * view all share the extraction instead of racing it.
 */
internal object BuiltinRelayMixArtworkLoader {

    private val lock = Any()

    @Volatile
    private var cached: BuiltinRelayMixArtwork? = null

    /**
     * The artwork when it is already extracted, without
     * extracting: the process cache, or a marker + cover check
     * on disk (the full 96-file check runs in [ensure]). Lets
     * a reopened drawer paint on the first frame. Null while
     * never extracted — the caller then calls [ensure].
     */
    fun extractedOrNull(context: Context): BuiltinRelayMixArtwork? {
        cached?.let { return it }
        val packsDir = StickerPackFiles.packsDir(context.applicationContext)
        val artwork = artworkIn(packsDir)
        val marker = File(artwork.dir, MARKER_FILE_NAME)
        val ready = runCatching {
            marker.readText().trim() == ZIP_SHA256 &&
                artwork.coverFile.length() > 0L
        }.getOrDefault(false)
        return if (ready) artwork.also { cached = it } else null
    }

    /**
     * The artwork, extracting the bundled pack first when
     * needed. Call only while the pack is visible or being
     * sent — a removed Relay Mix must not extract. Null on
     * any verification or IO failure (the section then shows
     * its header with no stickers rather than wrong art).
     */
    suspend fun ensure(context: Context): BuiltinRelayMixArtwork? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                cached?.takeIf { isComplete(it.dir) }?.let { return@synchronized it }
                val appContext = context.applicationContext
                val packsDir = StickerPackFiles.packsDir(appContext)
                val existing = artworkIn(packsDir)
                if (isComplete(existing.dir)) {
                    return@synchronized existing.also { cached = it }
                }
                val zipBytes = runCatching {
                    val encoded = appContext.assets.open(ASSET_PATH).use { it.readBytes() }
                    Base64.getMimeDecoder().decode(encoded)
                }.getOrNull()?.takeIf { it.size == ZIP_SIZE_BYTES }
                    ?: return@synchronized null
                extract(zipBytes, packsDir, ZIP_SHA256)
                    ?.also { cached = it }
            }
        }

    /** The artwork shape for [packsDir], whether extracted yet or not. */
    internal fun artworkIn(packsDir: File): BuiltinRelayMixArtwork {
        val dir = File(packsDir, BUILTIN_RELAY_MIX_PACK_ID)
        return BuiltinRelayMixArtwork(
            dir = dir,
            coverFile = File(dir, BUILTIN_RELAY_MIX_COVER_FILE),
            items = builtinRelayMixPackItems().map { item ->
                BuiltinRelayMixItem(
                    file = item.file,
                    emoji = item.emoji,
                    sortOrder = item.sortOrder,
                    artworkFile = File(dir, item.file),
                )
            },
        )
    }

    /** Marker matches and every sticker file is present and non-empty. */
    internal fun isComplete(
        dir: File,
        expectedSha256: String = ZIP_SHA256,
    ): Boolean = runCatching {
        File(dir, MARKER_FILE_NAME).readText().trim() == expectedSha256 &&
            builtinRelayMixPackItems().all { File(dir, it.file).length() > 0L }
    }.getOrDefault(false)

    /**
     * Verifies [zipBytes] against [expectedSha256] and the
     * pack manifest, then installs it under [packsDir]
     * atomically (staging sibling + rename, marker last).
     * Null — with nothing installed — on any mismatch.
     * Internal with the digest as a parameter so tests can
     * drive it with a crafted pack.
     */
    internal fun extract(
        zipBytes: ByteArray,
        packsDir: File,
        expectedSha256: String,
    ): BuiltinRelayMixArtwork? {
        val entries = readExpectedEntries(zipBytes)
            ?.takeIf { sha256Hex(zipBytes) == expectedSha256 }
            ?.takeIf { manifestMatches(it.getValue(MANIFEST_FILE_NAME)) }
            ?: return null
        val artwork = artworkIn(packsDir)
        val staging = File(packsDir, ".$BUILTIN_RELAY_MIX_PACK_ID.staging")
        val written = runCatching {
            packsDir.mkdirs()
            staging.deleteRecursively()
            check(staging.mkdirs()) { "staging dir" }
            for ((name, bytes) in entries) {
                File(staging, name).outputStream().use { it.write(bytes) }
            }
            File(staging, MARKER_FILE_NAME).writeText(expectedSha256)
            installStaging(staging, artwork.dir)
        }.getOrDefault(false)
        if (!written) {
            runCatching { staging.deleteRecursively() }
            return null
        }
        return artwork.takeIf { isComplete(it.dir, expectedSha256) }
    }

    /**
     * Renames [staging] onto [target], moving any incomplete
     * earlier extraction aside first and restoring it if the
     * rename fails. Same parent dir, so renames never cross
     * filesystems.
     */
    private fun installStaging(staging: File, target: File): Boolean {
        val trash = File(target.parentFile, ".$BUILTIN_RELAY_MIX_PACK_ID.old")
        runCatching { trash.deleteRecursively() }
        val movedAside = !target.exists() || target.renameTo(trash)
        if (!movedAside) return false
        if (!staging.renameTo(target)) {
            if (trash.exists()) trash.renameTo(target)
            return false
        }
        runCatching { trash.deleteRecursively() }
        return true
    }

    /**
     * The ZIP's entries, only when they are exactly the
     * manifest plus `1.webp`..`96.webp`, each non-empty and
     * bounded — no paths, extras or duplicates ever reach
     * the filesystem.
     */
    private fun readExpectedEntries(zipBytes: ByteArray): Map<String, ByteArray>? {
        val expected = builtinRelayMixPackItems().map { it.file }.toSet() +
            MANIFEST_FILE_NAME
        val entries = LinkedHashMap<String, ByteArray>()
        val read = runCatching {
            ZipInputStream(zipBytes.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (entry.isDirectory || name !in expected || name in entries) {
                        return@runCatching false
                    }
                    val bytes = zip.readBytes()
                    if (bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) {
                        return@runCatching false
                    }
                    entries[name] = bytes
                    entry = zip.nextEntry
                }
            }
            entries.keys == expected
        }.getOrDefault(false)
        return if (read) entries else null
    }

    /** The manifest describes exactly this pack: title/author/cover/items. */
    private fun manifestMatches(manifestBytes: ByteArray): Boolean = runCatching {
        val root = Json.parseToJsonElement(manifestBytes.decodeToString()).jsonObject
        val stickers = root["stickers"]?.jsonArray ?: return@runCatching false
        root.stringField("title") == RELAY_MIX_TITLE &&
            root.stringField("author") == "Relay" &&
            root.stringField("cover") == BUILTIN_RELAY_MIX_COVER_FILE &&
            stickers.size == BUILTIN_RELAY_MIX_STICKER_COUNT &&
            stickersMatch(stickers)
    }.getOrDefault(false)

    private fun stickersMatch(stickers: JsonArray): Boolean =
        stickers.withIndex().all { (index, element) ->
            val item = element as? JsonObject ?: return@all false
            item.stringField("file") == "${index + 1}.webp" &&
                item.stringField("emoji") == BUILTIN_RELAY_MIX_EMOJI
        }

    private fun JsonObject.stringField(name: String): String? =
        runCatching { this[name]?.jsonPrimitive?.content }.getOrNull()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Per-entry bound; the largest real sticker is ~115 KB. */
    private const val MAX_ENTRY_BYTES = 512 * 1024
}

/**
 * The built-in artwork as Compose state: paints at once when
 * already extracted, extracts on IO while [enabled] (the pack
 * visible / its view open), and stays null while disabled —
 * a removed Relay Mix extracts nothing.
 */
@Composable
internal fun rememberBuiltinRelayMixArtwork(
    enabled: Boolean,
): State<BuiltinRelayMixArtwork?> {
    val context = LocalContext.current
    return produceState(
        initialValue = if (enabled) {
            BuiltinRelayMixArtworkLoader.extractedOrNull(context)
        } else {
            null
        },
        enabled,
    ) {
        value = if (enabled) {
            BuiltinRelayMixArtworkLoader.ensure(context)
        } else {
            null
        }
    }
}
