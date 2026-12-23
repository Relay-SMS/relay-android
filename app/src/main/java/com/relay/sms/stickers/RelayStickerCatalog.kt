/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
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
 *
 * The catalog response and cover art are cached on disk for
 * [CATALOG_CACHE_TTL_MS] so reopening Discover costs zero
 * server hits; stale entries revalidate conditionally
 * (If-None-Match), so unchanged art answers 304 with no body.
 * Cover URLs are versioned by content hash, and the explicit
 * client cache keeps repeat opens/scrolls off the network
 * entirely (Coil's sticker disk cache is disabled because
 * local/decrypted sticker bytes must not be retained there).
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

/**
 * The Discover row art for one catalog pack. An explicit
 * cover wins; a pack without one (the animated packs have
 * no uploaded cover, so the server sent cover_url null and
 * Discover showed no icon at all — Kristin 2026-12-17)
 * falls back to the static first-frame social image, then
 * the full-size first sticker. Pure, unit-tested.
 */
internal fun catalogCoverUrl(
    coverUrl: String?,
    socialImageUrl: String?,
    previewCoverUrl: String?,
): String? = listOf(coverUrl, socialImageUrl, previewCoverUrl)
    .firstOrNull { !it.isNullOrBlank() && it != "null" }

/** How long cached catalog/cover data is served with no network. */
internal const val CATALOG_CACHE_TTL_MS: Long = 24L * 60 * 60 * 1000

/** One persisted catalog response: body, when fetched, its ETag. */
internal data class CatalogCacheEntry(
    val body: String,
    val fetchedAtMs: Long,
    val etag: String?,
)

/** What a catalog load should do, given the cache. Pure. */
internal sealed interface CatalogFetchDecision {
    /** Fresh cache: serve it, zero network. */
    data class UseCache(val entry: CatalogCacheEntry) : CatalogFetchDecision

    /** Stale (or forced) with an ETag: conditional request. */
    data class Revalidate(val entry: CatalogCacheEntry) : CatalogFetchDecision

    /** No usable cache: full request. */
    data object FetchFresh : CatalogFetchDecision
}

/**
 * The cache decision (Kristin 2026-12-14): fresh cache wins
 * outright unless [force] (the Retry button); a stale or
 * forced entry with an ETag revalidates conditionally; an
 * entry without an ETag cannot revalidate, so it fetches
 * fresh (the stale body still backs a failed request).
 * Pure, unit-tested.
 */
internal fun catalogFetchDecision(
    entry: CatalogCacheEntry?,
    nowMs: Long,
    force: Boolean,
): CatalogFetchDecision = when {
    entry == null -> CatalogFetchDecision.FetchFresh
    !force && nowMs - entry.fetchedAtMs < CATALOG_CACHE_TTL_MS ->
        CatalogFetchDecision.UseCache(entry)
    entry.etag != null -> CatalogFetchDecision.Revalidate(entry)
    else -> CatalogFetchDecision.FetchFresh
}

/** What a revalidation / fetch response means for the cache. Pure. */
internal enum class CatalogResponseAction {
    /** 304: keep the cached body, refresh its timestamp. */
    REFRESH_CACHED,

    /** 200: replace the cache with the new body + ETag. */
    REPLACE_CACHE,

    /** Failure: serve the stale cache if there is one. */
    SERVE_STALE_OR_FAIL,
}

/** Maps an HTTP status (null = no response) to its cache action. Pure. */
internal fun catalogResponseAction(statusCode: Int?): CatalogResponseAction =
    when {
        statusCode == HttpURLConnection.HTTP_NOT_MODIFIED ->
            CatalogResponseAction.REFRESH_CACHED
        statusCode != null && statusCode in 200..299 ->
            CatalogResponseAction.REPLACE_CACHE
        else -> CatalogResponseAction.SERVE_STALE_OR_FAIL
    }

/** Stable on-disk identity for one versioned cover URL. Pure. */
internal fun catalogCoverCacheKey(url: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Whether a cached cover may be served without any network. Pure. */
internal fun catalogCoverIsFresh(fetchedAtMs: Long, nowMs: Long): Boolean =
    fetchedAtMs > 0 && nowMs - fetchedAtMs in 0 until CATALOG_CACHE_TTL_MS

object RelayStickerCatalog {
    const val BASE_URL = "https://getrelaysms.com"
    private const val MAX_CATALOG_BYTES = 512 * 1024
    private const val MAX_PACK_BYTES = 25 * 1024 * 1024

    // v2: pre-2026-12-22 cached bodies hold the featured-only
    // catalog; a new name forces one fresh fetch so Discover
    // shows every Show-in-app pack immediately after update.
    private const val CACHE_FILE_NAME = "sticker_catalog_cache_v2.json"
    private const val COVER_CACHE_DIR = "sticker_catalog_covers"
    private const val MAX_COVER_BYTES = 2 * 1024 * 1024
    private const val MAX_COVER_CACHE_BYTES = 20L * 1024 * 1024
    private const val MAX_COVER_CACHE_FILES = 200

    /**
     * Published Show-in-app catalog packs, featured first,
     * then sort order and newest; null on
     * failure with no cache to fall back on. A fresh cached
     * catalog (under [CATALOG_CACHE_TTL_MS]) is served with
     * zero network unless [force]; a stale one revalidates
     * with If-None-Match and a 304 reuses the cached body.
     */
    suspend fun fetchCatalog(
        context: Context,
        force: Boolean = false,
    ): List<RelayCatalogPack>? = withContext(Dispatchers.IO) {
        val cacheFile = File(context.filesDir, CACHE_FILE_NAME)
        val entry = readCache(cacheFile)
        val decision = catalogFetchDecision(
            entry,
            System.currentTimeMillis(),
            force,
        )
        when (decision) {
            is CatalogFetchDecision.UseCache -> parseCatalog(decision.entry.body)
            is CatalogFetchDecision.Revalidate ->
                fetchAndCache(cacheFile, decision.entry)
            CatalogFetchDecision.FetchFresh -> fetchAndCache(cacheFile, entry)
        }
    }

    /**
     * One network round: conditional when [entry] carries an
     * ETag. 304 refreshes the cached entry's timestamp and
     * reuses its body; 200 replaces the cache; anything else
     * serves the stale entry when there is one.
     */
    private fun fetchAndCache(
        cacheFile: File,
        entry: CatalogCacheEntry?,
    ): List<RelayCatalogPack>? {
        val response = fetchCatalogResponse(entry?.etag)
        return when (catalogResponseAction(response?.statusCode)) {
            CatalogResponseAction.REFRESH_CACHED -> {
                if (entry == null) {
                    null
                } else {
                    val refreshed = entry.copy(
                        fetchedAtMs = System.currentTimeMillis(),
                        etag = response?.etag ?: entry.etag,
                    )
                    writeCache(cacheFile, refreshed)
                    parseCatalog(refreshed.body)
                }
            }
            CatalogResponseAction.REPLACE_CACHE -> {
                val body = response?.body ?: return entry?.let { parseCatalog(it.body) }
                val fresh = CatalogCacheEntry(
                    body = String(body, Charsets.UTF_8),
                    fetchedAtMs = System.currentTimeMillis(),
                    etag = response.etag,
                )
                writeCache(cacheFile, fresh)
                parseCatalog(fresh.body)
            }
            CatalogResponseAction.SERVE_STALE_OR_FAIL ->
                entry?.let { parseCatalog(it.body) }
        }
    }

    private class CatalogResponse(
        val statusCode: Int,
        val body: ByteArray?,
        val etag: String?,
    )

    /** GET the catalog, conditionally when [etag] is known. */
    private fun fetchCatalogResponse(etag: String?): CatalogResponse? =
        runCatching {
            val connection = URL("$BASE_URL/api/stickers/catalog")
                .openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            try {
                val status = connection.responseCode
                val body = if (status in 200..299) {
                    readCapped(connection, MAX_CATALOG_BYTES)
                } else {
                    null
                }
                // An over-cap 200 is a failure, not a cache entry.
                if (status in 200..299 && body == null) {
                    CatalogResponse(statusCode = -1, body = null, etag = null)
                } else {
                    CatalogResponse(status, body, connection.getHeaderField("ETag"))
                }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    private fun readCache(cacheFile: File): CatalogCacheEntry? = runCatching {
        if (!cacheFile.isFile || cacheFile.length() > MAX_CATALOG_BYTES * 2L) {
            return@runCatching null
        }
        val json = JSONObject(cacheFile.readText(Charsets.UTF_8))
        val body = json.optString("body")
        if (body.isBlank() || body.length > MAX_CATALOG_BYTES) {
            null
        } else {
            CatalogCacheEntry(
                body = body,
                fetchedAtMs = json.optLong("fetched_at"),
                etag = json.optString("etag").takeIf { it.isNotBlank() },
            )
        }
    }.getOrNull()

    /** Atomic-ish cache write: temp file, then rename over. */
    private fun writeCache(cacheFile: File, entry: CatalogCacheEntry) {
        runCatching {
            val json = JSONObject()
                .put("body", entry.body)
                .put("fetched_at", entry.fetchedAtMs)
                .put("etag", entry.etag ?: "")
            val temp = File(cacheFile.parentFile, "$CACHE_FILE_NAME.tmp")
            temp.writeText(json.toString(), Charsets.UTF_8)
            if (!temp.renameTo(cacheFile)) {
                cacheFile.writeText(json.toString(), Charsets.UTF_8)
                temp.delete()
            }
        }
    }

    /** The already-cached cover file, with no network or freshness check. */
    fun cachedCoverFile(context: Context, url: String): File? {
        if (!url.startsWith("$BASE_URL/")) return null
        val file = File(File(context.filesDir, COVER_CACHE_DIR), catalogCoverCacheKey(url))
        return file.takeIf { it.isFile && it.length() in 1..MAX_COVER_BYTES.toLong() }
    }

    /**
     * A persistent local cover file. Fresh (<24h) entries make
     * zero network requests; stale entries revalidate with
     * If-None-Match and reuse the file on 304/failure. Only
     * Relay's own host is fetched. Concurrent rows for the
     * same URL may race harmlessly: writes are temp+rename.
     */
    suspend fun fetchCoverFile(context: Context, url: String): File? =
        withContext(Dispatchers.IO) {
            if (!url.startsWith("$BASE_URL/")) return@withContext null
            val file = File(File(context.filesDir, COVER_CACHE_DIR), catalogCoverCacheKey(url))
            val meta = readCoverMeta(file)
            val cached = cachedCoverFile(context, url)
            if (cached != null && meta != null &&
                catalogCoverIsFresh(meta.fetchedAtMs, System.currentTimeMillis())
            ) {
                return@withContext cached
            }
            val response = fetchCoverResponse(url, meta?.etag)
            when (catalogResponseAction(response?.statusCode)) {
                CatalogResponseAction.REFRESH_CACHED -> {
                    if (cached == null) {
                        null
                    } else {
                        writeCoverMeta(
                            file,
                            CatalogCacheEntry(
                                body = "",
                                fetchedAtMs = System.currentTimeMillis(),
                                etag = response?.etag ?: meta?.etag,
                            ),
                        )
                        cached
                    }
                }
                CatalogResponseAction.REPLACE_CACHE -> {
                    val bytes = response?.body ?: return@withContext cached
                    writeCover(file, bytes)
                    writeCoverMeta(
                        file,
                        CatalogCacheEntry(
                            body = "",
                            fetchedAtMs = System.currentTimeMillis(),
                            etag = response.etag,
                        ),
                    )
                    pruneCoverCache(file.parentFile)
                    cachedCoverFile(context, url) ?: cached
                }
                CatalogResponseAction.SERVE_STALE_OR_FAIL -> cached
            }
        }

    private fun readCoverMeta(file: File): CatalogCacheEntry? = runCatching {
        val metaFile = File(file.path + ".meta")
        if (!metaFile.isFile || metaFile.length() > 4096) return@runCatching null
        val json = JSONObject(metaFile.readText(Charsets.UTF_8))
        CatalogCacheEntry(
            body = "",
            fetchedAtMs = json.optLong("fetched_at"),
            etag = json.optString("etag").takeIf { it.isNotBlank() },
        )
    }.getOrNull()

    private fun writeCoverMeta(file: File, entry: CatalogCacheEntry) {
        runCatching {
            file.parentFile?.mkdirs()
            val json = JSONObject()
                .put("fetched_at", entry.fetchedAtMs)
                .put("etag", entry.etag ?: "")
            val metaFile = File(file.path + ".meta")
            val temp = File(metaFile.path + ".tmp")
            temp.writeText(json.toString(), Charsets.UTF_8)
            if (!temp.renameTo(metaFile)) {
                metaFile.writeText(json.toString(), Charsets.UTF_8)
                temp.delete()
            }
        }
    }

    private fun writeCover(file: File, bytes: ByteArray) {
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
        }
    }

    /** Oldest-first bound so Discover art cannot grow without limit. */
    private fun pruneCoverCache(dir: File?) {
        runCatching {
            val files = dir?.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".meta") && !it.name.endsWith(".tmp") }
                ?.sortedBy { it.lastModified() }
                ?: return@runCatching
            var total = files.sumOf { it.length() }
            var count = files.size
            for (file in files) {
                if (total <= MAX_COVER_CACHE_BYTES && count <= MAX_COVER_CACHE_FILES) break
                total -= file.length()
                count -= 1
                File(file.path + ".meta").delete()
                file.delete()
            }
        }
    }

    private fun fetchCoverResponse(url: String, etag: String?): CatalogResponse? =
        runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            try {
                val status = connection.responseCode
                val body = if (status in 200..299) {
                    readCapped(connection, MAX_COVER_BYTES)
                } else {
                    null
                }
                if (status in 200..299 && body == null) {
                    CatalogResponse(statusCode = -1, body = null, etag = null)
                } else {
                    CatalogResponse(status, body, connection.getHeaderField("ETag"))
                }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    /**
     * One published pack by slug, including a store-only pack that
     * Discover deliberately does not list. Used by pack-page and
     * received-link installs; null when unpublished or unreachable.
     */
    suspend fun fetchPack(slug: String): RelayCatalogPack? =
        withContext(Dispatchers.IO) {
            if (!slug.matches(Regex("[a-z0-9][a-z0-9-]{0,63}"))) {
                return@withContext null
            }
            val bytes = fetchBytes(
                "$BASE_URL/api/stickers/packs/$slug",
                MAX_CATALOG_BYTES,
            ) ?: return@withContext null
            runCatching {
                val pack = JSONObject(String(bytes, Charsets.UTF_8))
                    .optJSONObject("pack") ?: return@runCatching null
                parsePack(pack)
            }.getOrNull()
        }

    private fun parsePack(p: JSONObject): RelayCatalogPack? {
        val slug = p.optString("slug")
        val title = p.optString("title")
        val download = p.optString("download_url")
        if (slug.isBlank() || title.isBlank() || download.isBlank()) return null
        return RelayCatalogPack(
            slug = slug,
            title = title,
            author = p.optString("author", "Relay"),
            description = p.optString("description"),
            category = p.optString("category"),
            stickerCount = p.optInt("sticker_count"),
            featured = p.optBoolean("featured"),
            coverUrl = catalogCoverUrl(
                p.optString("cover_url"),
                p.optString("social_image_url"),
                p.optString("preview_cover_url"),
            )?.let { absolute(it) },
            downloadUrl = absolute(download),
            sha256 = p.optString("sha256"),
        )
    }

    private fun parseCatalog(body: String): List<RelayCatalogPack>? =
        runCatching {
            val packs = JSONObject(body).optJSONArray("packs")
                ?: return@runCatching emptyList()
            (0 until packs.length()).mapNotNull { i ->
                packs.optJSONObject(i)?.let { parsePack(it) }
            }
        }.getOrNull()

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
            readCapped(connection, maxBytes)
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /** The response body, or null when it exceeds [maxBytes]. */
    private fun readCapped(
        connection: HttpURLConnection,
        maxBytes: Int,
    ): ByteArray? = connection.inputStream.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > maxBytes) return@use null
        }
        out.toByteArray()
    }
}
