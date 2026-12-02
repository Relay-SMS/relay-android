/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

// The file is named for the `.tgs` format it parses (like Apng.kt),
// not for its single data class — the file-name rule is suppressed
// for the whole file.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.data.stickers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/**
 * Telegram animated stickers (`.tgs`): a gzipped Lottie JSON. Pure
 * JVM — gunzip (capped, so a hostile file cannot expand without
 * bound), parse the JSON, and check the canvas size against the
 * same 512px rule as every other sticker. Rendering is the app
 * module's job (lottie-compose); this file only validates and
 * hands back the JSON text.
 *
 * Video stickers (`.webm`) are NOT supported: the importer refuses
 * them with a clear message rather than dropping them silently.
 */

/** A validated `.tgs` sticker: its Lottie JSON and canvas size. */
data class TelegramStickerInfo(
    val json: String,
    val width: Int,
    val height: Int,
)

/** True when [bytes] starts with the gzip magic every `.tgs` file carries. */
fun isTelegramStickerBytes(bytes: ByteArray): Boolean =
    bytes.size >= 2 &&
        bytes[0] == GZIP_MAGIC_0 &&
        bytes[1] == GZIP_MAGIC_1

/**
 * Validates `.tgs` bytes, or null when they are not a usable Lottie
 * sticker: not gzip, decompressed JSON over
 * [StickerPackLimits.MAX_TGS_JSON_BYTES], not a JSON object, no
 * positive `w`/`h` canvas, no frame rate / frame range, or no
 * layers. The byte cap and the 512px rule are the caller's
 * ([validateStickerImage] applies both).
 */
fun parseTelegramSticker(bytes: ByteArray): TelegramStickerInfo? {
    val json = gunzipCapped(bytes, StickerPackLimits.MAX_TGS_JSON_BYTES)
    val root = json?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }
    if (json == null || root == null) return null
    val width = root.intField("w")?.takeIf { it > 0 }
    val height = root.intField("h")?.takeIf { it > 0 }
    val layers = (root["layers"] as? JsonArray)?.takeIf { it.isNotEmpty() }
    if (width == null || height == null || layers == null) return null
    if (!root.hasValidTiming()) return null
    return TelegramStickerInfo(json = json, width = width, height = height)
}

/** A positive frame rate and a non-empty frame range (`fr` / `ip` / `op`). */
private fun JsonObject.hasValidTiming(): Boolean {
    val frameRate = doubleField("fr") ?: return false
    val inPoint = doubleField("ip") ?: return false
    val outPoint = doubleField("op") ?: return false
    return frameRate > 0.0 && outPoint > inPoint
}

/** Gunzips [bytes] to text, refusing output over [capBytes]. Null on any failure. */
private fun gunzipCapped(bytes: ByteArray, capBytes: Long): String? = runCatching {
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(bytes)).use { gzip ->
        val buffer = ByteArray(GUNZIP_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = gzip.read(buffer)
            if (read < 0) break
            total += read
            if (total > capBytes) return@runCatching null
            out.write(buffer, 0, read)
        }
    }
    out.toString(Charsets.UTF_8.name())
}.getOrNull()

private fun JsonObject.intField(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull

private fun JsonObject.doubleField(name: String): Double? =
    (this[name] as? JsonPrimitive)?.doubleOrNull

private const val GZIP_MAGIC_0: Byte = 0x1F
private const val GZIP_MAGIC_1: Byte = 0x8B.toByte()
private const val GUNZIP_BUFFER_BYTES = 8 * 1024
