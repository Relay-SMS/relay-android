/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.data.stickers.PackLink
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.data.stickers.classifyPackLink
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackInstallSource
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Round A — backs the sticker picker + install flow.
 *
 * The install state machine ([InstallUiState]) covers all three
 * import paths (zip, signal.art link, loose images) plus the
 * Telegram guidance: a `t.me/addstickers` link is accepted and
 * answered with conversion guidance, never with a failed download.
 * The gate applies ONLY to SELF_IMPORT installs (the plus icon);
 * [installReceivedPack] is the ungated entry point for a pack
 * received from a friend (free even after trial).
 */
@HiltViewModel
class StickerPackViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: StickerPackRepository,
    private val signalDownloader: SignalStickerPackDownloader = SignalStickerPackDownloader(),
    @IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    /** Every installed pack, newest first, with its items. */
    val packs: StateFlow<List<StickerPack>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _installState = MutableStateFlow<InstallUiState>(InstallUiState.Idle)
    val installState: StateFlow<InstallUiState> = _installState.asStateFlow()

    /**
     * The importer, with the device-side transparency scan wired in:
     * the header check runs in the data module, and this pixel scan
     * (a file can carry an alpha channel yet be fully opaque) runs
     * here, on the bytes, via a temp file that is deleted right after.
     */
    private val importer = StickerPackImporter(
        imageInspector = { bytes ->
            val temp = File(context.cacheDir, "sticker_check_${System.nanoTime()}.tmp")
            try {
                temp.outputStream().use { it.write(bytes) }
                hasTransparentPixel(temp)
            } catch (_: Exception) {
                true
            } finally {
                runCatching { temp.delete() }
            }
        },
    )

    fun resetInstallState() {
        _installState.update { InstallUiState.Idle }
    }

    /** Installs a `.zip` picked from storage (Relay / Signal / bare images). */
    fun installZip(zipBytes: ByteArray, zipFileName: String) {
        installFromAssembled(
            assemble = { importer.importZip(zipBytes, zipFileName) },
            source = StickerPackInstallSource.SELF_IMPORT,
        )
    }

    /**
     * Installs a pack from a pasted link. Signal links download from
     * Signal's CDN; Telegram links yield [InstallUiState.TelegramLink]
     * (convert first, then import the ZIP); anything else yields
     * [InstallUiState.Rejected] with INVALID_MANIFEST.
     */
    fun installFromLink(rawText: String) {
        viewModelScope.launch {
            _installState.update { InstallUiState.Working }
            when (val link = classifyPackLink(rawText)) {
                is PackLink.Signal -> {
                    when (val downloaded = signalDownloader.download(link.packId, link.packKeyHex)) {
                        is SignalStickerPackDownloader.DownloadResult.Ready ->
                            installReady(downloaded.assembled, StickerPackInstallSource.SELF_IMPORT)
                        is SignalStickerPackDownloader.DownloadResult.Rejected ->
                            _installState.update { InstallUiState.Rejected(downloaded.reason) }
                    }
                }
                is PackLink.Telegram ->
                    _installState.update { InstallUiState.TelegramLink(link.url) }
                PackLink.Unknown ->
                    _installState.update {
                        InstallUiState.Rejected(StickerPackRepository.InstallRejection.INVALID_MANIFEST)
                    }
            }
        }
    }

    /** Installs loose images picked one by one (title + per-image emoji from the UI). */
    fun installImages(
        images: Map<String, ByteArray>,
        title: String,
        author: String?,
        emojis: Map<String, String>,
    ) {
        installFromAssembled(
            assemble = { importer.assembleFromImages(images, title, author, emojis) },
            source = StickerPackInstallSource.SELF_IMPORT,
        )
    }

    /**
     * Installs a pack received from a friend (a Relay `.zip` shared
     * into Relay). NOT gated — free even after trial. The received
     * entry point is wired for the share-receive path; the plus-icon
     * flow always uses [installZip] (SELF_IMPORT, gated).
     */
    fun installReceivedPack(zipBytes: ByteArray, zipFileName: String) {
        installFromAssembled(
            assemble = { importer.importZip(zipBytes, zipFileName) },
            source = StickerPackInstallSource.RECEIVED_PACK,
        )
    }

    private fun installFromAssembled(
        assemble: () -> StickerPackImporter.AssembleResult,
        source: StickerPackInstallSource,
    ) {
        viewModelScope.launch {
            _installState.update { InstallUiState.Working }
            val assembled = withContext(io) { assemble() }
            when (assembled) {
                is StickerPackImporter.AssembleResult.Ready -> installReady(assembled, source)
                is StickerPackImporter.AssembleResult.Rejected ->
                    _installState.update { InstallUiState.Rejected(assembled.reason) }
            }
        }
    }

    private suspend fun installReady(
        assembled: StickerPackImporter.AssembleResult.Ready,
        source: StickerPackInstallSource,
    ) {
        val result = repository.installAssembledPack(
            pack = assembled.pack.pack,
            stickerBytes = assembled.pack.stickerBytes,
            source = source,
        )
        _installState.update {
            when (result) {
                is StickerPackRepository.InstallResult.Installed ->
                    InstallUiState.Installed(result.pack)
                is StickerPackRepository.InstallResult.AlreadyInstalled ->
                    InstallUiState.AlreadyInstalled(result.pack)
                is StickerPackRepository.InstallResult.Rejected ->
                    InstallUiState.Rejected(result.reason)
                StickerPackRepository.InstallResult.GateRefused ->
                    InstallUiState.GateRefused
            }
        }
    }

    /** Removes a pack (rows + files); already-sent stickers are unaffected. */
    fun removePack(id: String) {
        viewModelScope.launch { repository.removePack(id) }
    }

    /**
     * Exports a pack as a `.zip` for the OS share sheet (never gated).
     * The zip is written to `cacheDir/sticker_share/` and served
     * through the FileProvider `sticker_share` cache-path entry.
     */
    suspend fun exportPackUri(pack: StickerPack): Uri? = withContext(io) {
        val zipBytes = repository.exportPackZip(pack.id) ?: return@withContext null
        runCatching {
            val dir = File(context.cacheDir, "sticker_share").apply { mkdirs() }
            val file = File(dir, "sticker-pack-${pack.id}.zip")
            file.outputStream().use { it.write(zipBytes) }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
    }

    /** The file of one sticker, for Coil rendering in the picker/detail view. */
    fun stickerFile(packId: String, fileName: String): File =
        StickerPackFiles.stickerFile(context, packId, fileName)
}

/** The install flow's UI state, observed by the install sheet. */
sealed interface InstallUiState {
    data object Idle : InstallUiState
    data object Working : InstallUiState
    data class Installed(val pack: StickerPack) : InstallUiState
    data class AlreadyInstalled(val pack: StickerPack) : InstallUiState
    data class Rejected(val reason: StickerPackRepository.InstallRejection) : InstallUiState

    /** The gate refused a plus-icon install (Pro tier, later). */
    data object GateRefused : InstallUiState

    /** A Telegram link: convertible elsewhere, not importable here. */
    data class TelegramLink(val url: String) : InstallUiState
}
