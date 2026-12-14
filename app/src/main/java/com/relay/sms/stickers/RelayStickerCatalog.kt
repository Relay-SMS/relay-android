/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Relay's hosted sticker catalog (Kristin 2026-12-14): packs
 * Kristin publishes in Admin -> Stickers on getrelaysms.com,
 * listed in the manage screen's Discover tab and installed
 * with one tap, like Signal's own catalog. User-initiated
 * only: the catalog loads when the Discover tab opens, a pack
 * downloads when Install is tapped, and nothing polls. The
 * download is verified against the catalog's SHA-256 before
 * the importer ever sees it.
 */
data class RelayCatalogPack(
    val slug: String,
    val title: String,
    val author: String,
    val description: String,
    val category: String,
    val stickerCount: Int,
    val featured: Boolean,
    val coverUrl: String?,
    val downloadUrl: String,
    val sha256: String,
)

object RelayStickerCatalog {

    const val BASE_URL = "https://getrelaysms.com"
    private const val MAX_CATALOG_BYTES = 512 * 1024
    private const val MAX_PACK_BYTES = 25 * 1024 * 1024

    /** Published catalog packs, featured first; null on any failure. */
    suspend fun fetchCatalog(): List<RelayCatalogPack>? = withContext(Dispatchers.IO) {
        val body = fetchBytes("$BASE_URL/api/stickers/catalog", MAX_CATALOG_BYTES)
            ?: return@withContext null
        runCatching {
            val packs = JSONObject(String(body, Charsets.UTF_8)).optJSONArray("packs")
                ?: return@runCatching emptyList()
            (0 until packs.length()).mapNotNull { i ->
                val p = packs.optJSONObject(i) ?: return@mapNotNull null
                val slug = p.optString("slug")
                val title = p.optString("title")
                val download = p.optString("download_url")
                if (slug.isBlank() || title.isBlank() || download.isBlank()) {
                    null
                } else {
                    RelayCatalogPack(
                        slug = slug,
                        title = title,
                        author = p.optString("author", "Relay"),
                        description = p.optString("description"),
                        category = p.optString("category"),
                        stickerCount = p.optInt("sticker_count"),
                        featured = p.optBoolean("featured"),
                        coverUrl = p.optString("cover_url")
                            .takeIf { it.isNotBlank() && it != "null" }
                            ?.let { absolute(it) },
                        downloadUrl = absolute(download),
                        sha256 = p.optString("sha256"),
                    )
                }
            }
        }.getOrNull()
    }

    /**
     * The pack ZIP bytes, or null on failure / checksum
     * mismatch. Only Relay's own host is ever fetched: a
     * catalog entry pointing elsewhere is refused.
     */
    suspend fun downloadPack(pack: RelayCatalogPack): ByteArray? =
        withContext(Dispatchers.IO) {
            if (!pack.downloadUrl.startsWith("$BASE_URL/")) return@withContext null
            val bytes = fetchBytes(pack.downloadUrl, MAX_PACK_BYTES)
                ?: return@withContext null
            if (pack.sha256.isNotBlank()) {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                if (!digest.equals(pack.sha256, ignoreCase = true)) {
                    return@withContext null
                }
            }
            bytes
        }

    private fun absolute(path: String): String =
        if (path.startsWith("http")) path else BASE_URL + path

    private fun fetchBytes(url: String, maxBytes: Int): ByteArray? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) return@runCatching null
            connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > maxBytes) return@runCatching null
                }
                out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}
