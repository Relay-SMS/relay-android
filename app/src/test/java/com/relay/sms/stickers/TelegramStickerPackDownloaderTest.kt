/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.stickers.parseRelayManifest
import com.relay.sms.domain.repository.StickerPackRepository.InstallRejection
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The batched Telegram proxy flow: meta, then sequential
 * session batches merged into one Relay pack ZIP, with
 * progress, one retry on 429 / transient failure, the pack
 * caps, and honest Unavailable vs Rejected mapping. The
 * transport is scripted — no network.
 */
class TelegramStickerPackDownloaderTest {

    private data class Call(val url: String, val headers: Map<String, String>)

    private class Harness(
        private val handler: (Call) -> TelegramFetchResponse,
    ) {
        val calls = mutableListOf<Call>()
        val sleeps = mutableListOf<Long>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val downloader = TelegramStickerPackDownloader(
            transport = TelegramTransport { url, headers, _ ->
                val call = Call(url, headers)
                calls += call
                handler(call)
            },
            sleeper = { sleeps += it },
        )

        fun download(setName: String = "Cats_By_Example") =
            runBlocking {
                downloader.download(setName) { done, total ->
                    progress += done to total
                }
            }
    }

    private fun metaJson(
        count: Int = 10,
        batchSize: Int = 8,
        batches: Int = 2,
        title: String = "Cats",
        skippedVideo: Int = 0,
    ): ByteArray {
        val stickers = (0 until count).joinToString(",") {
            """{"index":$it,"emoji":"🐱"}"""
        }
        return (
            """{"setName":"Cats_By_Example","title":"$title","count":$count,""" +
                """"skippedVideo":$skippedVideo,""" +
                """"batchSize":$batchSize,"batches":$batches,"stickers":[$stickers],""" +
                """"session":"sess-1"}"""
            ).toByteArray()
    }

    private fun batchZip(range: IntRange, ext: String = "webp"): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (index in range) {
                zip.putNextEntry(ZipEntry("$index.$ext"))
                zip.write(byteArrayOf(index.toByte(), 1, 2, 3))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun ok(body: ByteArray) =
        TelegramFetchResponse(status = 200, body = body, retryAfter = null)

    private fun status(code: Int, retryAfter: String? = null) =
        TelegramFetchResponse(status = code, body = null, retryAfter = retryAfter)

    /** Meta for 10 stickers, then batches 0..7 and 8..9. */
    private fun happyHandler(call: Call): TelegramFetchResponse = when {
        call.url.endsWith("/meta") -> ok(metaJson())
        call.url.endsWith("/batch/0") -> ok(batchZip(0..7))
        call.url.endsWith("/batch/8") -> ok(batchZip(8..9))
        else -> status(404)
    }

    @Test
    fun `meta then sequential batches merge into one pack zip with progress`() {
        val harness = Harness(::happyHandler)
        val result = harness.download()

        assertThat(result).isInstanceOf(
            TelegramStickerPackDownloader.DownloadResult.Ready::class.java,
        )
        val ready = result as TelegramStickerPackDownloader.DownloadResult.Ready
        assertThat(harness.progress)
            .containsExactly(0 to 10, 8 to 10, 10 to 10).inOrder()
        assertThat(harness.calls.map { it.url }).containsExactly(
            "https://getrelaysms.com/api/stickers/telegram/Cats_By_Example/meta",
            "https://getrelaysms.com/api/stickers/telegram/Cats_By_Example/batch/0",
            "https://getrelaysms.com/api/stickers/telegram/Cats_By_Example/batch/8",
        ).inOrder()
        // The session rides only on the batch requests.
        assertThat(harness.calls[0].headers).isEmpty()
        assertThat(harness.calls[1].headers["X-Relay-Telegram-Session"])
            .isEqualTo("sess-1")
        assertThat(harness.calls[2].headers["X-Relay-Telegram-Session"])
            .isEqualTo("sess-1")

        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(ready.zipBytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes()
                entry = zip.nextEntry
            }
        }
        assertThat(entries.keys).containsExactly(
            "manifest.json", "0.webp", "1.webp", "2.webp", "3.webp", "4.webp",
            "5.webp", "6.webp", "7.webp", "8.webp", "9.webp",
        )
        val manifest = parseRelayManifest(entries.getValue("manifest.json"))!!
        assertThat(manifest.title).isEqualTo("Cats")
        assertThat(manifest.telegramSetName).isEqualTo("Cats_By_Example")
        assertThat(manifest.cover).isEqualTo("0.webp")
        assertThat(manifest.stickers.map { it.file })
            .containsExactlyElementsIn((0..9).map { "$it.webp" }).inOrder()
        assertThat(manifest.stickers.map { it.emoji }.toSet())
            .containsExactly("🐱")
    }

    @Test
    fun `503 is unavailable with no retry`() {
        val harness = Harness { status(503) }
        assertThat(harness.download())
            .isEqualTo(TelegramStickerPackDownloader.DownloadResult.Unavailable)
        assertThat(harness.calls).hasSize(1)
        assertThat(harness.sleeps).isEmpty()
    }

    @Test
    fun `unknown set is rejected`() {
        val harness = Harness { status(404) }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.DOWNLOAD_FAILED,
            ),
        )
        assertThat(harness.calls).hasSize(1)
    }

    @Test
    fun `a 429 batch retries once after retry-after`() {
        var batchAttempts = 0
        val harness = Harness { call ->
            if (call.url.endsWith("/batch/0") && batchAttempts++ == 0) {
                status(429, retryAfter = "5")
            } else {
                happyHandler(call)
            }
        }
        val result = harness.download()
        assertThat(result).isInstanceOf(
            TelegramStickerPackDownloader.DownloadResult.Ready::class.java,
        )
        assertThat(harness.sleeps).containsExactly(5_000L)
    }

    @Test
    fun `retry-after is capped and a second 429 is unavailable`() {
        val harness = Harness { call ->
            if (call.url.endsWith("/meta")) {
                ok(metaJson())
            } else {
                status(429, retryAfter = "999")
            }
        }
        assertThat(harness.download())
            .isEqualTo(TelegramStickerPackDownloader.DownloadResult.Unavailable)
        assertThat(harness.sleeps)
            .containsExactly(TelegramStickerPackDownloader.MAX_RETRY_AFTER_MS)
        // Meta plus the batch and its one retry — no more.
        assertThat(harness.calls).hasSize(3)
    }

    @Test
    fun `a transient batch failure retries once`() {
        var batchAttempts = 0
        val harness = Harness { call ->
            if (call.url.endsWith("/batch/8") && batchAttempts++ == 0) {
                status(502)
            } else {
                happyHandler(call)
            }
        }
        val result = harness.download()
        assertThat(result).isInstanceOf(
            TelegramStickerPackDownloader.DownloadResult.Ready::class.java,
        )
        assertThat(harness.sleeps).containsExactly(1_000L)
    }

    @Test
    fun `network failure twice is unavailable`() {
        val harness = Harness { throw IOException("no network") }
        assertThat(harness.download())
            .isEqualTo(TelegramStickerPackDownloader.DownloadResult.Unavailable)
        assertThat(harness.calls).hasSize(2)
    }

    @Test
    fun `over 200 stickers refuses before any batch`() {
        val harness = Harness { ok(metaJson(count = 201, batches = 26)) }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.TOO_MANY_STICKERS,
            ),
        )
        assertThat(harness.calls).hasSize(1)
    }

    @Test
    fun `a webm sticker refuses as unsupported webm`() {
        val harness = Harness { call ->
            when {
                call.url.endsWith("/meta") -> ok(metaJson(count = 2, batches = 1))
                else -> ok(batchZip(0..1, ext = "webm"))
            }
        }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.UNSUPPORTED_WEBM,
            ),
        )
    }

    @Test
    fun `a sticker over the per-sticker cap refuses`() {
        val big = ByteArrayOutputStream()
        ZipOutputStream(big).use { zip ->
            zip.putNextEntry(ZipEntry("0.webp"))
            zip.write(ByteArray(300 * 1024 + 1))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("1.webp"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
        }
        val harness = Harness { call ->
            if (call.url.endsWith("/meta")) {
                ok(metaJson(count = 2, batches = 1))
            } else {
                ok(big.toByteArray())
            }
        }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.DOWNLOAD_FAILED,
            ),
        )
    }

    @Test
    fun `a short batch refuses instead of installing a partial pack`() {
        val harness = Harness { call ->
            when {
                call.url.endsWith("/meta") -> ok(metaJson())
                call.url.endsWith("/batch/0") -> ok(batchZip(0..7))
                else -> ok(batchZip(8..8))
            }
        }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.DOWNLOAD_FAILED,
            ),
        )
    }

    @Test
    fun `an invalid set name never reaches the network`() {
        val harness = Harness(::happyHandler)
        assertThat(harness.download("not a set name!")).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.INVALID_MANIFEST,
            ),
        )
        assertThat(harness.calls).isEmpty()
    }

    @Test
    fun `an all-video pack refusal says webm not download failed`() {
        val harness = Harness {
            TelegramFetchResponse(
                status = 422,
                body = null,
                retryAfter = null,
                errorCode = "unsupported_sticker_format",
            )
        }
        assertThat(harness.download()).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.UNSUPPORTED_WEBM,
            ),
        )
        assertThat(harness.calls).hasSize(1)
    }

    @Test
    fun `proxy error codes map to their honest rejection`() {
        assertThat(
            telegramFailureFor(404, "telegram_set_not_found"),
        ).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.PACK_NOT_FOUND,
            ),
        )
        assertThat(
            telegramFailureFor(413, "telegram_pack_too_large"),
        ).isEqualTo(
            TelegramStickerPackDownloader.DownloadResult.Rejected(
                InstallRejection.PACK_TOO_LARGE,
            ),
        )
        assertThat(
            parseTelegramErrorCode(
                """{"error":"unsupported_sticker_format","videoCount":30}"""
                    .toByteArray(),
            ),
        ).isEqualTo("unsupported_sticker_format")
    }

    @Test
    fun `skipped video count rides along on a mixed pack`() {
        val harness = Harness { call ->
            when {
                call.url.endsWith("/meta") ->
                    ok(metaJson(count = 2, batches = 1, skippedVideo = 3))
                else -> ok(batchZip(0..1))
            }
        }
        val ready = harness.download()
            as TelegramStickerPackDownloader.DownloadResult.Ready
        assertThat(ready.skippedVideo).isEqualTo(3)
    }
}
