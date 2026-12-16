/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Round A — Relay's own pack manifest (Signal-inspired, our own format):
 *
 * ```json
 * {"format":"relay-sticker-pack","version":1,"id":"<uuid>","title":"…",
 *  "author":"…","cover":"0.webp",
 *  "stickers":[{"file":"0.webp","emoji":"😂"}]}
 * ```
 *
 * `title` is required; `author` is optional; `cover` defaults to the
 * first sticker; the pack id is a random UUID at import (stable per
 * device, used for dedup). A Signal pack zip has NO manifest.json —
 * its manifest is a protobuf on Signal's CDN — so the Signal importer
 * builds this model from the decrypted manifest instead of parsing
 * one. A zip of bare images has no manifest either: the importer
 * assembles one (title from the zip file name, one emoji slot per
 * image, default 😀).
 */
@Serializable
data class RelayPackManifest(
    val format: String = StickerPackLimits.MANIFEST_FORMAT,
    val version: Int = StickerPackLimits.MANIFEST_VERSION,
    /** Random UUID; absent in a hand-written manifest → generated at import. */
    val id: String? = null,
    val title: String,
    val author: String? = null,
    /** Cover file name; null → first sticker. */
    val cover: String? = null,
    /**
     * For a Signal-origin pack, the hex pack key from its install
     * link, so the pack can be sent on as that link. Absent in
     * custom packs and in manifests written before keys were stored.
     */
    val signalPackKey: String? = null,
    /**
     * For a Telegram-origin pack, the case-sensitive
     * sticker-set name from its install link, so the pack
     * can be sent on as that link. Absent in custom packs
     * and in manifests written before set names were stored.
     * A malformed value is dropped at import, never stored.
     */
    val telegramSetName: String? = null,
    /**
     * For a Relay-hosted catalog pack, its catalog slug, so
     * the pack can be sent on as that link. Absent in
     * custom packs and in manifests written before slugs
     * were stored. A malformed value is dropped at import,
     * never stored.
     */
    val relayCatalogSlug: String? = null,
    val stickers: List<RelayPackSticker>,
)

@Serializable
data class RelayPackSticker(
    val file: String,
    val emoji: String,
)

/**
 * A parsed + validated pack, ready to install: the manifest plus the
 * sticker bytes keyed by file name, plus the domain pack the
 * repository stores. Validation failures are reported as
 * [PackValidationError], never thrown past the importer boundary.
 */
data class ParsedPack(
    val manifest: RelayPackManifest,
    val stickerBytes: Map<String, ByteArray>,
    val pack: com.relay.sms.domain.stickers.StickerPack,
    /**
     * True when the pack itself carried no name and [pack]'s title
     * was derived instead (from the zip file name, or the generic
     * fallback): the import UI offers that title in an editable
     * name field before installing. A pack with its own name
     * (Relay / Signal manifest title) installs as-is, no prompt.
     */
    val titleIsDerived: Boolean = false,
    val importSummary: StickerImportSummary = StickerImportSummary(),
) {
    /** This pack renamed to [title] (trimmed; blank keeps the current title). */
    fun withTitle(title: String): ParsedPack {
        val clean = title.trim().ifEmpty { pack.title }
        return copy(
            manifest = manifest.copy(title = clean),
            pack = pack.copy(title = clean),
            titleIsDerived = false,
        )
    }
}

/** Plain import outcome: what landed, what was skipped and why. */
data class StickerImportSummary(
    val kept: Int = 0,
    val converted: Int = 0,
    val skipped: List<SkippedSticker> = emptyList(),
) {
    data class SkippedSticker(val name: String, val reason: String)
    val skippedCount: Int get() = skipped.size
}

sealed interface PackValidationError {
    data object InvalidFormat : PackValidationError
    data object UnsupportedVersion : PackValidationError
    data object MissingTitle : PackValidationError
    data object EmptyPack : PackValidationError
    data object TooManyStickers : PackValidationError
    data class UnknownStickerFile(val file: String) : PackValidationError
    data class DuplicateFile(val file: String) : PackValidationError
    data class BadEmoji(val emoji: String) : PackValidationError
}

private val manifestJson = Json {
    ignoreUnknownKeys = true
    isLenient = false
}

/** Parses a `manifest.json`; `null` when it is not valid JSON / shape. */
fun parseRelayManifest(bytes: ByteArray): RelayPackManifest? =
    runCatching { manifestJson.decodeFromString<RelayPackManifest>(bytes.decodeToString()) }
        .getOrNull()

/** Serialises a manifest for the pack dir's `manifest.json` + export. */
fun RelayPackManifest.toJsonBytes(): ByteArray =
    manifestJson.encodeToString(this).toByteArray(Charsets.UTF_8)

/**
 * Structural validation of a parsed pack (manifest shape + sticker
 * list). Per-file checks (size, dimensions, transparency) run in
 * [validateStickerImage] — the importer applies both, in this order.
 */
fun validateParsedPack(manifest: RelayPackManifest, filesPresent: Set<String>): PackValidationError? {
    return when {
        manifest.format != StickerPackLimits.MANIFEST_FORMAT -> PackValidationError.InvalidFormat
        manifest.version != StickerPackLimits.MANIFEST_VERSION -> PackValidationError.UnsupportedVersion
        manifest.title.isBlank() -> PackValidationError.MissingTitle
        manifest.stickers.isEmpty() -> PackValidationError.EmptyPack
        manifest.stickers.size > StickerPackLimits.MAX_STICKERS_PER_PACK -> PackValidationError.TooManyStickers
        else -> stickerListError(manifest.stickers, filesPresent)
    }
}

/** The first failing sticker in the list (duplicate / missing file / blank emoji), or null. */
private fun stickerListError(
    stickers: List<RelayPackSticker>,
    filesPresent: Set<String>,
): PackValidationError? {
    val seen = mutableSetOf<String>()
    for (sticker in stickers) {
        val error = when {
            !seen.add(sticker.file) -> PackValidationError.DuplicateFile(sticker.file)
            sticker.file !in filesPresent -> PackValidationError.UnknownStickerFile(sticker.file)
            sticker.emoji.isBlank() -> PackValidationError.BadEmoji(sticker.emoji)
            else -> null
        }
        if (error != null) return error
    }
    return null
}

/** The cover file: the manifest's `cover`, else the first sticker. */
fun RelayPackManifest.effectiveCoverFile(): String =
    cover?.takeIf { it.isNotBlank() } ?: stickers.first().file

/**
 * A synced pack's carried Signal pack key, only when it can
 * form a real source link: a 32-hex Signal pack id and a
 * 64-hex key. Anything else is dropped, never stored — the
 * pack itself still syncs and sends as a file.
 */
internal fun SyncedStickerPack.validSignalPackKey(): String? =
    signalPackKey?.takeIf { key ->
        id.length == 32 && id.all { it.isHexDigit() } &&
            key.length == 64 && key.all { it.isHexDigit() }
    }

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * A synced pack's carried Telegram set name, only when it
 * is exactly the link shape (`[A-Za-z0-9_]{1,64}`,
 * case-sensitive). Anything else is dropped, never stored —
 * the pack itself still syncs and sends as a file.
 */
internal fun SyncedStickerPack.validTelegramSetName(): String? =
    validTelegramSetName(telegramSetName)

/**
 * A synced pack's carried Relay catalog slug, only when it
 * is exactly the catalog shape (`[a-z0-9][a-z0-9-]{0,63}`).
 * Anything else is dropped, never stored — the pack itself
 * still syncs and sends as a file.
 */
internal fun SyncedStickerPack.validRelayCatalogSlug(): String? =
    validRelayCatalogSlug(relayCatalogSlug)
