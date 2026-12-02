/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.relay.sms.data.stickers.SignalStickerCrypto
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.data.stickers.StickerPackLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.net.ssl.HttpsURLConnection

/**
 * Round A — downloads a Signal sticker pack from Signal's CDN.
 *
 * Endpoints (verified against signalstickers-client / stickerclient):
 * `https://cdn.signal.org/stickers/{pack_id}/manifest.proto` and
 * `https://cdn.signal.org/stickers/{pack_id}/full/{sticker_id}`.
 * Every blob is decrypted with the pack key ([SignalStickerCrypto]):
 * a manifest that fails to decrypt, or a sticker that fails, aborts
 * the whole download — a half-decrypted pack is never installed.
 *
 * Plain `HttpURLConnection` on `Dispatchers.IO`: no new dependency,
 * no auth (the pack id + key ARE the capability — Signal's packs are
 * read-only, indexed by id, encrypted with the key). Downloads are
 * capped ([MAX_PACK_BYTES]) so a hostile link cannot fill the disk.
 * A Telegram link never reaches here (see [classifyPackLink]).
 *
 * Certificate pin: `cdn.signal.org` serves a self-signed certificate
 * issued by "Signal Messenger" itself — it is in no public trust store,
 * so a plain connection fails TLS validation even though the server is
 * reachable. The fetches below therefore use [SignalStickerCa]'s pinned
 * `SSLContext`, which trusts ONLY Signal's root CA (the default hostname
 * verifier is kept). See [SignalStickerCa] for the full story.
 */
class SignalStickerPackDownloader @Inject constructor() {

    /** Outcome of a Signal pack download (before install). */
    sealed interface DownloadResult {
        data class Ready(val assembled: StickerPackImporter.AssembleResult.Ready) : DownloadResult
        data class Rejected(
            val reason: com.relay.sms.domain.repository.StickerPackRepository.InstallRejection,
        ) : DownloadResult
    }

    suspend fun download(packId: String, packKeyHex: String): DownloadResult =
        withContext(Dispatchers.IO) {
            val packKey = hexToBytes(packKeyHex)
                ?: return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DECRYPT_FAILED,
                )
            val keys = runCatching { SignalStickerCrypto.deriveKeys(packKey) }.getOrNull()
                ?: return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DECRYPT_FAILED,
                )
            val manifestBlob = fetchBytes("$CDN_BASE/$packId/manifest.proto")
                ?: return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DOWNLOAD_FAILED,
                )
            val manifestBytes = SignalStickerCrypto.decryptAttachment(manifestBlob, keys)
                ?: return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DECRYPT_FAILED,
                )
            val manifest = SignalStickerCrypto.parseManifestProto(manifestBytes)
                ?: return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.INVALID_MANIFEST,
                )
            // Count check BEFORE downloading any sticker: an over-limit
            // pack is refused from the manifest alone.
            if (manifest.stickerIds.size > StickerPackLimits.MAX_STICKERS_PER_PACK) {
                return@withContext DownloadResult.Rejected(
                    com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.TOO_MANY_STICKERS,
                )
            }
            val stickerBytesById = mutableMapOf<Int, ByteArray>()
            for (stickerId in manifest.stickerIds) {
                val blob = fetchBytes("$CDN_BASE/$packId/full/$stickerId")
                    ?: return@withContext DownloadResult.Rejected(
                        com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DOWNLOAD_FAILED,
                    )
                val bytes = SignalStickerCrypto.decryptAttachment(blob, keys)
                    ?: return@withContext DownloadResult.Rejected(
                        com.relay.sms.domain.repository.StickerPackRepository.InstallRejection.DECRYPT_FAILED,
                    )
                stickerBytesById[stickerId] = bytes
            }
            val assembled = StickerPackImporter().assembleFromSignal(
                packId,
                manifest,
                stickerBytesById,
                packKeyHex = packKeyHex,
            )
            when (assembled) {
                is StickerPackImporter.AssembleResult.Ready -> DownloadResult.Ready(assembled)
                is StickerPackImporter.AssembleResult.Rejected ->
                    DownloadResult.Rejected(assembled.reason)
            }
        }

    /** One GET, capped; `null` on any non-200, timeout or over-cap body. */
    private fun fetchBytes(url: String): ByteArray? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            if (connection is HttpsURLConnection) {
                SignalStickerCa.sslContext?.let { connection.sslSocketFactory = it.socketFactory }
            }
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_PACK_BYTES) return@runCatching null
                    out.write(buffer, 0, read)
                }
            }
            out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    companion object {
        const val CDN_BASE = "https://cdn.signal.org/stickers"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_BYTES = 8 * 1024

        /** Per-file download cap: one sticker (300 KB) or the manifest, with headroom. */
        const val MAX_PACK_BYTES = 2 * 1024 * 1024
        private const val USER_AGENT = "Relay/1.0 (Android)"
    }
}

/** Hex (lower/upper) → bytes; `null` on odd length or bad digits. */
fun hexToBytes(hex: String): ByteArray? = runCatching {
    require(hex.length % 2 == 0)
    ByteArray(hex.length / 2) { index ->
        val high = hex[index * 2].digitToInt(16)
        val low = hex[index * 2 + 1].digitToInt(16)
        ((high shl 4) or low).toByte()
    }
}.getOrNull()
