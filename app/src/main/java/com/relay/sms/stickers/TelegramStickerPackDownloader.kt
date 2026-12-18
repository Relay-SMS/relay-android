/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.relay.sms.data.stickers.RelayPackManifest
import com.relay.sms.data.stickers.RelayPackSticker
import com.relay.sms.data.stickers.StickerPackLimits
import com.relay.sms.data.stickers.toJsonBytes
import com.relay.sms.domain.repository.StickerPackRepository.InstallRejection
import com.relay.sms.domain.stickers.validTelegramSetName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

/**
 * Downloads a Telegram sticker pack through Relay's own
 * sticker proxy, in batches so a large pack never rides on
 * one long request:
 *
 * 1. `GET https://getrelaysms.com/api/stickers/telegram/<name>/meta`
 *    answers `{setName, title, count, batchSize, batches,
 *    stickers: [{index, emoji}], session}`.
 * 2. `GET .../telegram/<name>/batch/<start>` with the
 *    `X-Relay-Telegram-Session` header from the meta answers
 *    a ZIP whose entries are `<index>.<ext>`, one batch at a
 *    time, sequentially, reporting progress after each.
 *
 * The batches are merged here into one Relay pack ZIP —
 * the sticker entries plus a `manifest.json` carrying the
 * title, cover, emoji slots and `telegramSetName` — and the
 * caller imports those bytes through the normal importer,
 * exactly like a catalog pack download. The merged pack is
 * capped like every other pack: at most
 * [StickerPackLimits.MAX_STICKERS_PER_PACK] stickers, each
 * at most [StickerPackLimits.MAX_STICKER_BYTES], the whole
 * ZIP at most [MAX_PACK_BYTES].
 *
 * User-initiated only: a pasted link, or Add Stickers on a
 * received pack card. Nothing polls. Until the server token
 * is configured the proxy answers 503 — that, a rate limit
 * that outlasts one retry, a session the proxy will not
 * honour, and any network failure are
 * [DownloadResult.Unavailable], and the paste flow falls
 * back to the convert-first guidance (keeping the set name
 * for the converted ZIP) instead of claiming a download
 * that did not happen. A pack the proxy refuses outright
 * (unknown set, stickers it cannot convert, a pack over
 * the caps) is [DownloadResult.Rejected] with the honest
 * reason. Each request retries once on 429 (waiting the
 * server's `Retry-After`, capped) or a transient failure.
 *
 * Plain `HttpURLConnection` on `Dispatchers.IO`, every
 * response capped so a hostile or broken answer cannot
 * fill the disk. Only Relay's own host is ever fetched,
 * and the set name is validated to its exact link shape
 * before it touches the URL.
 */
class TelegramStickerPackDownloader internal constructor(
    private val transport: TelegramTransport,
    private val sleeper: suspend (Long) -> Unit,
) {

    @Inject constructor() : this(HttpTelegramTransport, { delay(it) })

    /** Outcome of a Telegram pack download (before import). */
    sealed interface DownloadResult {
        /** The merged pack ZIP bytes, ready for the importer. */
        data class Ready(
            val zipBytes: ByteArray,
            /** Video stickers the proxy skipped (mixed pack). */
            val skippedVideo: Int = 0,
        ) : DownloadResult {
            override fun equals(other: Any?): Boolean =
                other is Ready && zipBytes.contentEquals(other.zipBytes) &&
                    skippedVideo == other.skippedVideo

            override fun hashCode(): Int =
                31 * zipBytes.contentHashCode() + skippedVideo
        }

        /**
         * The proxy cannot serve this right now (503 — token
         * not configured yet — rate limited, or no network).
         * The paste flow shows the convert-first guidance; a
         * received pack card shows its honest failure.
         */
        data object Unavailable : DownloadResult

        /** The proxy refused this pack; [reason] is shown as-is. */
        data class Rejected(val reason: InstallRejection) : DownloadResult
    }

    /**
     * Downloads [setName], calling [onProgress] with
     * (downloaded, total) sticker counts after the meta
     * (0 of total) and after each batch. The callback runs
     * on the IO dispatcher.
     */
    suspend fun download(
        setName: String,
        onProgress: (downloaded: Int, total: Int) -> Unit = { _, _ -> },
    ): DownloadResult = withContext(Dispatchers.IO) {
        val name = validTelegramSetName(setName)
            ?: return@withContext DownloadResult.Rejected(
                InstallRejection.INVALID_MANIFEST,
            )
        downloadBatches(name, onProgress)
    }

    private suspend fun downloadBatches(
        name: String,
        onProgress: (downloaded: Int, total: Int) -> Unit,
    ): DownloadResult {
        val meta = when (val fetched = fetchMeta(name)) {
            is MetaResult.Failed -> return fetched.result
            is MetaResult.Ok -> fetched.meta
        }
        onProgress(0, meta.count)
        val entries = when (val fetched = fetchAllBatches(name, meta, onProgress)) {
            is BatchesResult.Failed -> return fetched.result
            is BatchesResult.Ok -> fetched.entries
        }
        val zip = buildPackZip(name, meta, entries)
            ?: return DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED)
        return DownloadResult.Ready(zip, meta.skippedVideo.coerceAtLeast(0))
    }

    /** The meta request, parsed and validated, or the honest failure. */
    private suspend fun fetchMeta(name: String): MetaResult {
        val response = fetchWithRetry(
            "$BASE_URL/api/stickers/telegram/$name/meta",
            headers = emptyMap(),
            maxBytes = MAX_META_BYTES,
        )
        val body = response.body
            ?: return MetaResult.Failed(
                telegramFailureFor(response.status, response.errorCode),
            )
        val meta = parseTelegramMeta(body)
            ?: return MetaResult.Failed(
                DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
            )
        validateMeta(meta)?.let { return MetaResult.Failed(it) }
        return MetaResult.Ok(meta)
    }

    /**
     * Every batch in order, merged into one entry map. Each
     * batch must contribute exactly its range (checked in
     * [mergeBatch]), so a complete loop is the whole pack;
     * the running total refuses past [MAX_PACK_BYTES] before
     * fetching more.
     */
    private suspend fun fetchAllBatches(
        name: String,
        meta: TelegramMeta,
        onProgress: (downloaded: Int, total: Int) -> Unit,
    ): BatchesResult {
        val entries = sortedMapOf<Int, Pair<String, ByteArray>>()
        var totalBytes = 0L
        var start = 0
        while (start < meta.count) {
            val batchCount = minOf(meta.batchSize, meta.count - start)
            val response = fetchWithRetry(
                "$BASE_URL/api/stickers/telegram/$name/batch/$start",
                headers = mapOf(SESSION_HEADER to meta.session),
                maxBytes = telegramBatchCapBytes(batchCount),
            )
            val body = response.body
                ?: return BatchesResult.Failed(
                    telegramFailureFor(response.status, response.errorCode),
                )
            when (val merged = mergeBatch(body, start, batchCount, entries)) {
                is MergeResult.Failed -> return BatchesResult.Failed(merged.result)
                is MergeResult.Ok -> totalBytes += merged.addedBytes
            }
            if (totalBytes > MAX_PACK_BYTES) {
                return BatchesResult.Failed(
                    DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
                )
            }
            start += batchCount
            onProgress(entries.size, meta.count)
        }
        return BatchesResult.Ok(entries)
    }

    private sealed interface MetaResult {
        data class Ok(val meta: TelegramMeta) : MetaResult
        data class Failed(val result: DownloadResult) : MetaResult
    }

    private sealed interface BatchesResult {
        data class Ok(val entries: Map<Int, Pair<String, ByteArray>>) : BatchesResult
        data class Failed(val result: DownloadResult) : BatchesResult
    }

    /** The meta checks that refuse before any batch is fetched. */
    private fun validateMeta(meta: TelegramMeta): DownloadResult.Rejected? = when {
        meta.count <= 0 ->
            DownloadResult.Rejected(InstallRejection.EMPTY_PACK)
        meta.count > StickerPackLimits.MAX_STICKERS_PER_PACK ->
            DownloadResult.Rejected(InstallRejection.TOO_MANY_STICKERS)
        meta.batchSize <= 0 || meta.batchSize > StickerPackLimits.MAX_STICKERS_PER_PACK ->
            DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED)
        meta.batches != null &&
            meta.batches != (meta.count + meta.batchSize - 1) / meta.batchSize ->
            DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED)
        // The session rides in a header: a blank, oversized or
        // whitespace-bearing value is a broken meta, not a header
        // to hand HttpURLConnection (which would throw on it).
        meta.session.isBlank() || meta.session.length > MAX_SESSION_LENGTH ||
            meta.session.any { it <= ' ' } ->
            DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED)
        else -> null
    }

    /**
     * One GET with a single retry on 429 / transient failure
     * (network error, 5xx other than the not-configured
     * 503). A 429 waits the server's `Retry-After`, capped
     * at [MAX_RETRY_AFTER_MS] so a hostile or broken header
     * cannot park the install sheet.
     */
    private suspend fun fetchWithRetry(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
    ): TelegramFetchResponse {
        val first = fetchOnce(url, headers, maxBytes)
        if (!isTelegramRetryable(first.status)) return first
        sleeper(telegramRetryDelayMs(first))
        return fetchOnce(url, headers, maxBytes)
    }

    private fun fetchOnce(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
    ): TelegramFetchResponse = try {
        transport.fetch(url, headers, maxBytes)
    } catch (_: IOException) {
        TelegramFetchResponse(status = null, body = null, retryAfter = null)
    }

    /**
     * Merges one batch ZIP into [entries] (index → file name
     * to bytes). Every entry must be `<index>.<ext>` inside
     * this batch's range, a supported sticker extension, and
     * within the per-sticker cap; a duplicate, an out-of-range
     * index, or a `.webm` refuses the whole pack honestly
     * rather than installing a silently partial one.
     */
    private fun mergeBatch(
        zipBytes: ByteArray,
        start: Int,
        batchCount: Int,
        entries: MutableMap<Int, Pair<String, ByteArray>>,
    ): MergeResult {
        var addedBytes = 0L
        var seenInBatch = 0
        try {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        when (val merged = mergeEntry(zip, entry.name, start, batchCount, entries)) {
                            is EntryResult.Failed -> return MergeResult.Failed(merged.result)
                            is EntryResult.Merged -> {
                                addedBytes += merged.addedBytes
                                seenInBatch++
                            }
                            EntryResult.Ignored -> Unit
                        }
                    }
                    entry = zip.nextEntry
                }
            }
        } catch (_: IOException) {
            return MergeResult.Failed(
                DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
            )
        }
        if (seenInBatch != batchCount) {
            return MergeResult.Failed(
                DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
            )
        }
        return MergeResult.Ok(addedBytes)
    }

    /**
     * One batch entry: a sticker merges, a non-sticker entry
     * is ignored but drained under a cap so a zip bomb hidden
     * in one cannot balloon.
     */
    private fun mergeEntry(
        zip: ZipInputStream,
        entryName: String,
        start: Int,
        batchCount: Int,
        entries: MutableMap<Int, Pair<String, ByteArray>>,
    ): EntryResult {
        val parsed = parseTelegramEntryName(entryName)
        return if (parsed == null) {
            if (readEntryCapped(zip, MAX_IGNORED_ENTRY_BYTES) == null) {
                EntryResult.Failed(
                    DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
                )
            } else {
                EntryResult.Ignored
            }
        } else {
            mergeStickerEntry(zip, parsed, start, batchCount, entries)
        }
    }

    /** One `<index>.<ext>` entry, validated then merged. */
    private fun mergeStickerEntry(
        zip: ZipInputStream,
        parsed: Pair<Int, String>,
        start: Int,
        batchCount: Int,
        entries: MutableMap<Int, Pair<String, ByteArray>>,
    ): EntryResult {
        val (index, ext) = parsed
        entryFailure(index, ext, start, batchCount, entries)?.let {
            return EntryResult.Failed(it)
        }
        val bytes = readEntryCapped(zip)
        if (bytes == null || bytes.isEmpty()) {
            return EntryResult.Failed(
                DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED),
            )
        }
        entries[index] = "$index.$ext" to bytes
        return EntryResult.Merged(bytes.size.toLong())
    }

    private sealed interface EntryResult {
        data class Merged(val addedBytes: Long) : EntryResult
        data object Ignored : EntryResult
        data class Failed(val result: DownloadResult.Rejected) : EntryResult
    }

    /** Why one batch entry refuses the pack, or null when it may merge. */
    private fun entryFailure(
        index: Int,
        ext: String,
        start: Int,
        batchCount: Int,
        entries: Map<Int, Pair<String, ByteArray>>,
    ): DownloadResult.Rejected? = when {
        ext == "webm" ->
            DownloadResult.Rejected(InstallRejection.UNSUPPORTED_WEBM)
        ext !in StickerPackLimits.SUPPORTED_EXTENSIONS ->
            DownloadResult.Rejected(InstallRejection.UNSUPPORTED_FORMAT)
        index !in start until start + batchCount || index in entries ->
            DownloadResult.Rejected(InstallRejection.DOWNLOAD_FAILED)
        else -> null
    }

    /** One entry's bytes, or null past [capBytes]. */
    private fun readEntryCapped(
        zip: ZipInputStream,
        capBytes: Long = StickerPackLimits.MAX_STICKER_BYTES,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > capBytes) return null
        }
        return out.toByteArray()
    }

    /**
     * The merged Relay pack ZIP: `manifest.json` (title,
     * cover = first sticker, emoji slots from the meta,
     * `telegramSetName` so the pack sends on as its link)
     * plus every sticker entry in index order. Null when
     * the finished ZIP would pass [MAX_PACK_BYTES].
     */
    private fun buildPackZip(
        requestedName: String,
        meta: TelegramMeta,
        entries: Map<Int, Pair<String, ByteArray>>,
    ): ByteArray? {
        val emojiByIndex = meta.stickers
            .filter {
                it.index in entries && it.emoji.isNotBlank() &&
                    it.emoji.length <= MAX_EMOJI_LENGTH
            }
            .associate { it.index to it.emoji }
        val ordered = entries.toSortedMap()
        val manifest = RelayPackManifest(
            title = meta.title.trim().take(MAX_TITLE_LENGTH)
                .ifEmpty { requestedName },
            cover = ordered.values.first().first,
            telegramSetName = validTelegramSetName(meta.setName) ?: requestedName,
            stickers = ordered.map { (index, file) ->
                RelayPackSticker(
                    file = file.first,
                    emoji = emojiByIndex[index] ?: DEFAULT_EMOJI,
                )
            },
        )
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(StickerPackLimits.MANIFEST_FILE_NAME))
            zip.write(manifest.toJsonBytes())
            zip.closeEntry()
            for ((fileName, bytes) in ordered.values) {
                zip.putNextEntry(ZipEntry(fileName))
                zip.write(bytes)
                zip.closeEntry()
                if (out.size() > MAX_PACK_BYTES) return null
            }
        }
        return out.toByteArray().takeIf { it.size <= MAX_PACK_BYTES }
    }

    private sealed interface MergeResult {
        data class Ok(val addedBytes: Long) : MergeResult
        data class Failed(val result: DownloadResult.Rejected) : MergeResult
    }

    companion object {
        const val BASE_URL = "https://getrelaysms.com"
        private const val SESSION_HEADER = "X-Relay-Telegram-Session"
        private const val BUFFER_BYTES = 16 * 1024

        /** Whole-ZIP cap, the catalog pack cap. */
        const val MAX_PACK_BYTES = 25 * 1024 * 1024

        /** The meta is small JSON; 200 emoji slots fit far under this. */
        private const val MAX_META_BYTES = 256 * 1024

        /** Longest a 429 `Retry-After` may park the one retry. */
        internal const val MAX_RETRY_AFTER_MS = 30_000L
        private const val DEFAULT_EMOJI = "😀"
        private const val MAX_SESSION_LENGTH = 512
        private const val MAX_TITLE_LENGTH = 200
        private const val MAX_EMOJI_LENGTH = 32
        private const val MAX_IGNORED_ENTRY_BYTES = 64L * 1024L
    }
}

/** The proxy's meta answer (see [TelegramStickerPackDownloader]). */
@Serializable
internal data class TelegramMeta(
    val setName: String = "",
    val title: String = "",
    val count: Int = 0,
    val skippedVideo: Int = 0,
    val batchSize: Int = 0,
    val batches: Int? = null,
    val stickers: List<TelegramMetaSticker> = emptyList(),
    val session: String = "",
)

@Serializable
internal data class TelegramMetaSticker(
    val index: Int,
    val emoji: String = "",
)

private val metaJson = Json { ignoreUnknownKeys = true }

/** Parses a meta body; null when it is not the protocol's JSON shape. */
internal fun parseTelegramMeta(bytes: ByteArray): TelegramMeta? =
    runCatching { metaJson.decodeFromString<TelegramMeta>(bytes.decodeToString()) }
        .getOrNull()

/** One transport answer: [status] null = no answer at all (network). */
internal data class TelegramFetchResponse(
    val status: Int?,
    val body: ByteArray?,
    val retryAfter: String?,
    /** The proxy's machine-readable error code, when it sent one. */
    val errorCode: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is TelegramFetchResponse && status == other.status &&
            retryAfter == other.retryAfter &&
            (body?.contentEquals(other.body ?: ByteArray(0)) ?: (other.body == null))

    override fun hashCode(): Int =
        31 * (31 * (status ?: 0) + (body?.contentHashCode() ?: 0)) +
            (retryAfter?.hashCode() ?: 0)
}

/** The GET seam: real HTTP in the app, a scripted fake in tests. */
internal fun interface TelegramTransport {
    /** One GET; [TelegramFetchResponse.body] null past [maxBytes] or on error status. */
    fun fetch(url: String, headers: Map<String, String>, maxBytes: Int): TelegramFetchResponse
}

/** The real transport: capped `HttpURLConnection`, Relay's host only. */
private object HttpTelegramTransport : TelegramTransport {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_BYTES = 16 * 1024
    private const val MAX_ERROR_BYTES = 4 * 1024
    private const val USER_AGENT = "Relay/1.0 (Android)"

    override fun fetch(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
    ): TelegramFetchResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            val status = connection.responseCode
            val body = if (status in 200..299) {
                readCapped(connection, maxBytes)
            } else {
                null
            }
            return TelegramFetchResponse(
                status = status,
                body = body,
                retryAfter = connection.getHeaderField("Retry-After"),
                errorCode = if (body == null) {
                    readErrorCode(connection)
                } else {
                    null
                },
            )
        } finally {
            connection.disconnect()
        }
    }

    /**
     * The proxy's `{"error": "<code>"}` from an error body,
     * read under a small cap; null when absent or unreadable.
     * This is what lets a refused pack say why (video stickers,
     * unknown set, too large) instead of blaming the connection.
     */
    private fun readErrorCode(connection: HttpURLConnection): String? =
        runCatching {
            val stream = connection.errorStream ?: return null
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER_BYTES)
                while (out.size() <= MAX_ERROR_BYTES) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                parseTelegramErrorCode(out.toByteArray())
            }
        }.getOrNull()

    /** The response body, or null when empty or past [maxBytes]. */
    private fun readCapped(connection: HttpURLConnection, maxBytes: Int): ByteArray? =
        connection.inputStream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > maxBytes) return@use null
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        }
}

/** 429 and transient failures (no answer, 5xx bar 503) retry once. */
internal fun isTelegramRetryable(status: Int?): Boolean =
    status == null || status == 429 ||
        (status in 500..599 && status != HttpURLConnection.HTTP_UNAVAILABLE)

/**
 * How long the one retry waits: a 429's `Retry-After`
 * seconds, capped; a fixed beat for transient failures.
 */
internal fun telegramRetryDelayMs(response: TelegramFetchResponse): Long {
    if (response.status != 429) return 1_000L
    val seconds = response.retryAfter?.trim()?.toLongOrNull()
        ?: return 2_000L
    return (seconds * 1_000L).coerceIn(0L, TelegramStickerPackDownloader.MAX_RETRY_AFTER_MS)
}

/**
 * The honest outcome for a request with no usable body:
 * the proxy not ready / rate limited / session refused /
 * server or network trouble is Unavailable (try again, or
 * convert first); any other refusal (unknown set, pack the
 * proxy will not serve, an over-cap 200) is Rejected.
 */
internal fun telegramFailureFor(
    status: Int?,
    errorCode: String? = null,
): TelegramStickerPackDownloader.DownloadResult = when {
    status == null || status == 401 || status == 403 || status == 429 ||
        status in 500..599 ->
        TelegramStickerPackDownloader.DownloadResult.Unavailable
    else -> TelegramStickerPackDownloader.DownloadResult.Rejected(
        when (errorCode) {
            // An all-video pack: say so, never "check your connection".
            "unsupported_sticker_format" -> InstallRejection.UNSUPPORTED_WEBM
            "telegram_set_not_found" -> InstallRejection.PACK_NOT_FOUND
            "telegram_set_empty" -> InstallRejection.EMPTY_PACK
            "telegram_pack_too_large" -> InstallRejection.PACK_TOO_LARGE
            "invalid_telegram_set_name" -> InstallRejection.INVALID_MANIFEST
            else -> InstallRejection.DOWNLOAD_FAILED
        },
    )
}

/** The `error` code from a proxy error body, or null. */
internal fun parseTelegramErrorCode(bytes: ByteArray): String? =
    runCatching {
        metaJson.decodeFromString<TelegramErrorBody>(bytes.decodeToString()).error
    }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 64 }

@Serializable
internal data class TelegramErrorBody(val error: String = "")

/** A batch response cap: every sticker at its cap, plus ZIP overhead. */
internal fun telegramBatchCapBytes(batchCount: Int): Int =
    (batchCount * StickerPackLimits.MAX_STICKER_BYTES + 1024L * 1024L)
        .coerceAtMost(TelegramStickerPackDownloader.MAX_PACK_BYTES.toLong())
        .toInt()

/** `<index>.<ext>` from a batch entry name, or null for non-sticker entries. */
internal fun parseTelegramEntryName(name: String): Pair<Int, String>? {
    val base = name.replace('\\', '/').substringAfterLast('/')
    val match = ENTRY_NAME.matchEntire(base) ?: return null
    val index = match.groupValues[1].toIntOrNull() ?: return null
    return index to match.groupValues[2].lowercase()
}

private val ENTRY_NAME = Regex("""(\d+)\.([A-Za-z0-9]+)""")
