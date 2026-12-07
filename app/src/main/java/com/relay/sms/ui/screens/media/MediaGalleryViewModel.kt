/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.media

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.data.media.probePngDimensions
import com.relay.sms.data.media.probeWebpDimensions
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.StickerPackOfferAttachment
import com.relay.sms.data.stickers.StickerPackOfferMessage
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.data.stickers.stickerPackTransfers
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.stickers.chunkedDisplayFile
import com.relay.sms.stickers.materializeChunkedMediaFile
import com.relay.sms.stickers.reassembleChunkAttachments
import com.relay.sms.sync.client.ClientAttachmentDownloader
import com.relay.sms.sync.client.ClientDownloadState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Issue #59 — les photos et vidéos d'une conversation, envoyées et reçues, en lecture seule.
 *
 * On y entre par le menu du fil, jamais d'ailleurs : une galerie de toutes les conversations mêlerait
 * celles du Coffre aux autres.
 */
@HiltViewModel
class MediaGalleryViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repo: ConversationRepository,
    /** Client mode C5 — the download states + request hook for not-yet-downloaded tiles. */
    private val downloader: ClientAttachmentDownloader,
    private val resolver: E2eMediaResolver,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val conversationId: Long = checkNotNull(savedStateHandle["conversationId"])

    // Round 33 — probed image dimensions, by attachment id: a probe
    // reads a header per file, but the media flow re-emits on every
    // DB change, so a probe runs once per attachment per process. A
    // failed probe is remembered too (in [probeAttempted] with no
    // cache entry), so a dead URI is not re-opened on every emission.
    // Round 36 — the probe covers PNG and WebP, and falls back to
    // the system MMS store when the cache file is gone.
    private val dimensionCache = ConcurrentHashMap<Long, Pair<Int, Int>>()
    private val probeAttempted = ConcurrentHashMap.newKeySet<Long>()

    /** `null` tant que la première lecture n'a pas répondu : l'écran ne dit pas « aucune photo » avant de savoir. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val media: StateFlow<List<Attachment>?> = repo.observeMedia(conversationId)
        .flatMapLatest { list ->
            if (list == null) {
                flowOf(null)
            } else {
                // Encrypted chunk parts carry only their ciphertext
                // name; the chunk name rides the media key (the
                // thread's rule) — resolve before collapsing.
                val fileIds = list
                    .mapNotNull { RelayMediaFilename.parse(it.fileName) }
                    .distinct()
                resolver.observeKeyNames(fileIds).map { keyNames ->
                    collapseChunkedMedia(list, keyNames)
                        .map { it.withProbedDimensions() }
                }
            }
        }
        .flowOn(Dispatchers.IO)
        .stateIn<List<Attachment>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    /** Details panel — Files tab: the non-photo, non-video attachments (`null` while loading). */
    val files: StateFlow<List<Attachment>?> = repo.observeFiles(conversationId)
        .stateIn<List<Attachment>?>(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    /** Le Coffre s'est refermé : l'écran sort, comme le fil, au lieu de prétendre qu'il n'y a rien. */
    val vaultHidden: StateFlow<Boolean> = repo.observeVaultHidden(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    /** Fresh resume-time re-read; see ThreadViewModel.isVaultStillHidden. */
    suspend fun isVaultStillHidden(): Boolean =
        repo.observeVaultHidden(conversationId).first()

    /** Client mode C5 — the download states, keyed by local attachment id (empty in hub mode). */
    val downloadStates: StateFlow<Map<Long, ClientDownloadState>> = downloader.states
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /** Client mode C5 — asks the downloader for an attachment's bytes (tap-to-download). */
    fun requestDownload(localAttachmentId: Long) {
        viewModelScope.launch {
            runCatching { downloader.request(localAttachmentId) }
        }
    }

    /** Client mode C5 — retries a failed download (tap-to-retry on a failed tile). */
    fun retryDownload(localAttachmentId: Long) {
        viewModelScope.launch {
            runCatching { downloader.retry(localAttachmentId) }
        }
    }

    /**
     * Round 33 — fills in image dimensions the import never stored:
     * incoming MMS rows carry `width`/`height` as `null`, so the
     * sticker filter's 512×512 arm could never fire for a received
     * sticker. A dimension-less image is probed from its bytes —
     * the file, or the provider stream for a `content://mms/part/…`
     * row — before the filter sees it. Anything else passes through
     * untouched, and a probe runs once per attachment (see
     * [dimensionCache]).
     *
     * Round 36 — the probe covers WebP as well as PNG (imported
     * stickers from a switcher's old app), and falls back to the
     * system MMS store when the cache file is gone (see
     * [Attachment.probeSystemStoreBytes]): an old sticker whose
     * file was pruned still has its bytes in the system store.
     */

    /**
     * Chunked HD media in the Photos/Videos tabs (Kristin
     * 2026-12-04 — HD photos/videos were missing there): the media
     * query also returns chunk rows (`relay-media-…`), and each
     * COMPLETE HD transfer collapses into ONE synthetic attachment
     * over the reassembled cache file (the thread bubble's file),
     * with the real MIME type from the chunk extension — so the
     * panel's Photos/Videos filters and tiles treat it like any
     * photo/video. Chunk rows themselves never list; an incomplete
     * transfer lists nothing until its last chunk lands. Grouping
     * is by transfer id + extension (the attachment rows carry no
     * direction/address; a transfer id is random per send).
     */
    private suspend fun collapseChunkedMedia(
        list: List<Attachment>,
        keyNames: Map<String, String?>,
    ): List<Attachment> {
        fun effectiveName(attachment: Attachment): String? {
            val fileId = RelayMediaFilename.parse(attachment.fileName)
            return if (fileId != null) keyNames[fileId] else attachment.fileName
        }
        val chunkRows = list.filter { parseMediaChunk(effectiveName(it)) != null }
        if (chunkRows.isEmpty()) {
            // Still drop encrypted pack/sticker chunk rows the
            // widened query returned — they are not media.
            return list.filter { RelayMediaFilename.parse(it.fileName) == null }
        }
        val offerMessages = chunkRows.map { attachment ->
            StickerPackOfferMessage(
                messageId = attachment.messageId,
                incoming = false,
                body = attachment.messageBody ?: "",
                attachments = listOf(
                    StickerPackOfferAttachment(
                        attachmentId = attachment.id,
                        fileName = effectiveName(attachment),
                    ),
                ),
            )
        }
        val byId = list.associateBy { it.id }
        val synthetic = stickerPackTransfers(offerMessages)
            .filter { it.complete && it.mediaExtension != null }
            .mapNotNull { transfer ->
                val ext = transfer.mediaExtension ?: return@mapNotNull null
                val parts = transfer.parts.mapNotNull { byId[it.attachmentId] }
                if (parts.size != transfer.parts.size) return@mapNotNull null
                val leader = parts.first()
                val dir = File(context.cacheDir, "chunked_media").apply { mkdirs() }
                val out = File(dir, "${transfer.transferId}.$ext")
                // Client mode (tablet): chunk bytes may not have
                // landed — ask for them; the flow re-emits as
                // they download and the file then reassembles.
                parts.filter { it.localUri.isBlank() && it.hubAttachmentId != null }
                    .forEach { part ->
                        viewModelScope.launch {
                            runCatching { downloader.request(part.id) }
                        }
                    }
                // Repair a bad cache file from the chunks rather
                // than trusting non-empty forever (grey tile).
                materializeChunkedMediaFile(out, ext) {
                    reassembleChunkAttachments(context, resolver, parts)
                }
                val displayFile = chunkedDisplayFile(
                    out,
                    File(dir, "${transfer.transferId}.thumb.jpg"),
                    ext,
                )
                leader.copy(
                    mimeType = chunkedMediaMimeType(ext),
                    fileName = "relay-media-${transfer.transferId}.$ext",
                    sizeBytes = parts.sumOf { it.sizeBytes },
                    localUri = displayFile?.absolutePath ?: "",
                    width = null,
                    height = null,
                    durationMs = null,
                    // Original received date (first chunk), not
                    // completion/repair — a late chunk must not
                    // re-date the tile to Today.
                    messageDate = parts.mapNotNull { it.messageDate }.minOrNull()
                        ?: leader.messageDate,
                )
            }
        val chunkIds = chunkRows.map { it.id }.toSet()
        val rest = list.filter {
            it.id !in chunkIds && RelayMediaFilename.parse(it.fileName) == null
        }
        return (rest + synthetic).sortedWith(
            compareByDescending<Attachment> { it.messageDate ?: 0L }
                .thenByDescending { it.id },
        )
    }

    /** MIME type for a chunked-media extension. */
    private fun chunkedMediaMimeType(extension: String): String =
        when (extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "mkv" -> "video/x-matroska"
            else -> "application/octet-stream"
        }

    private fun Attachment.withProbedDimensions(): Attachment {
        if (!isProbedImageType() || width != null || height != null) {
            return this
        }
        val cached = dimensionCache[id]
        if (cached != null) return copy(width = cached.first, height = cached.second)
        if (!probeAttempted.add(id)) return this
        val probed = probeImageBytes() ?: probeSystemStoreBytes()
        if (probed != null) dimensionCache[id] = probed
        return if (probed != null) {
            copy(width = probed.first, height = probed.second)
        } else {
            this
        }
    }

    /** Probes this attachment's image bytes (file or provider stream), or `null`. */
    private fun Attachment.probeImageBytes(): Pair<Int, Int>? {
        if (localUri.isBlank()) return null
        return runCatching {
            if (localUri.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(localUri))
                    ?.use { probeImageStream(it) }
            } else {
                File(localUri).inputStream().use { probeImageStream(it) }
            }
        }.getOrNull()
    }

    /**
     * Round 36 — the fallback for a pruned cache file: the bytes
     * are still in the system MMS store when the message was
     * written there (`mmsSystemId`, set on send). The part is
     * matched only when the MMS carries exactly one part of this
     * attachment's MIME type — a sticker message carries one
     * image, and with several this attachment cannot be told
     * apart from its siblings, so the probe stays silent (the
     * filter only hides on evidence). Returns `null` when there
     * is no system id, no matching part, or unreadable bytes.
     */
    private fun Attachment.probeSystemStoreBytes(): Pair<Int, Int>? {
        val systemId = mmsSystemId ?: return null
        val partId = runCatching {
            context.contentResolver.query(
                Uri.parse("content://mms/part"),
                arrayOf("_id", "ct"),
                "mid = ?",
                arrayOf(systemId.toString()),
                null,
            )?.use { cursor ->
                val matchingParts = ArrayList<Long>()
                while (cursor.moveToNext()) {
                    val contentType = cursor.getString(1)?.substringBefore(';')?.trim()
                    if (contentType.equals(mimeType.substringBefore(';').trim(), ignoreCase = true)) {
                        matchingParts += cursor.getLong(0)
                    }
                }
                matchingParts.singleOrNull()
            }
        }.getOrNull() ?: return null
        return runCatching {
            context.contentResolver.openInputStream(Uri.parse("content://mms/part/$partId"))
                ?.use { probeImageStream(it) }
        }.getOrNull()
    }

    /** Probes one image stream (PNG or WebP), or `null`. */
    private fun Attachment.probeImageStream(input: InputStream): Pair<Int, Int>? = when {
        mimeType.equals("image/png", ignoreCase = true) -> probePngDimensions(input)
        mimeType.equals("image/webp", ignoreCase = true) -> probeWebpDimensions(input)
        else -> null
    }

    /** Whether this attachment's bytes can be probed for dimensions (PNG or WebP). */
    private fun Attachment.isProbedImageType(): Boolean =
        mimeType.equals("image/png", ignoreCase = true) ||
            mimeType.equals("image/webp", ignoreCase = true)
}
