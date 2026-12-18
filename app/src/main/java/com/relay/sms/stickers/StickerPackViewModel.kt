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
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.stickers.PackLink
import com.relay.sms.data.stickers.StickerImportSummary
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.data.stickers.classifyPackLink
import com.relay.sms.data.stickers.relayCatalogPackMessage
import com.relay.sms.data.stickers.signalPackMessage
import com.relay.sms.data.stickers.splitStickerPackZip
import com.relay.sms.data.stickers.stickerPackChunkFileName
import com.relay.sms.data.stickers.telegramPackMessage
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackAccessPolicy
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.disambiguatedStickerPackTitle
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.e2e.E2eChunkRequest
import com.relay.sms.e2e.E2eChunkRetainedStore
import com.relay.sms.e2e.E2ePeerRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * Round A — backs the sticker picker + install flow.
 *
 * The install state machine ([InstallUiState]) covers all the
 * import paths (zip, signal.art link, loose images) plus
 * Telegram links: a `t.me/addstickers` link first downloads
 * through Relay's sticker proxy, and only when that is
 * unavailable does the conversion guidance answer — with the
 * set name retained, so the converted ZIP still installs as
 * that Telegram pack. Only custom creation is gated (Kristin
 * 2026-12-14): a ZIP or picked images assembled into the
 * user's own pack needs Pro, refused here before any work
 * and again at the repository. Signal links, Telegram links
 * (proxy or converted ZIP), and packs received from Relay
 * users install on Free.
 */
@HiltViewModel
class StickerPackViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: StickerPackRepository,
    private val contactRepository: ContactRepository,
    private val conversationRepository: ConversationRepository,
    private val peerRepository: E2ePeerRepository,
    private val envoyer: EnvoyerMessageUseCase,
    private val signalDownloader: SignalStickerPackDownloader = SignalStickerPackDownloader(),
    private val telegramDownloader: TelegramStickerPackDownloader =
        TelegramStickerPackDownloader(),
    @IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    /** Every installed pack with its items, manual order first. */
    val packs: StateFlow<List<StickerPack>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Packs in conflict with the phone's same-id pack, for
     * the one-time prompt and the manage screen's persistent
     * entry point. Empty on the hub phone: conflicts only
     * record on a linked device announcing to the hub.
     */
    val packConflicts: StateFlow<List<StickerPackConflictUi>> = combine(
        repository.observeAll(),
        repository.observePendingStickerPackChanges(),
    ) { packs, pending ->
        val byId = packs.associateBy { it.id }
        pending.conflictedPackIds.mapNotNull { id ->
            val pack = byId[id] ?: return@mapNotNull null
            StickerPackConflictUi(
                pack = pack,
                resolution = pending.conflictResolutions[id],
                prompted = id in pending.promptedConflictPackIds,
                keepBothTitle = disambiguatedStickerPackTitle(
                    pack.title,
                    packs.map { it.title },
                ),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The one-time prompt was shown for [id]: never prompt it again. */
    fun markConflictPrompted(id: String) {
        viewModelScope.launch {
            repository.markStickerPackConflictPrompted(id)
        }
    }

    /** Applies the user's conflict choice (see the repository contract). */
    fun resolveConflict(id: String, resolution: StickerPackConflictResolution) {
        viewModelScope.launch {
            repository.resolveStickerPackConflict(id, resolution)
        }
    }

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

    /**
     * Sender retention for chunked pack sends (missing-chunk
     * re-send), built from the context like the thread
     * ViewModel's store — the store serializes on a shared
     * lock, so this instance and the responder's injected
     * singleton cannot race each other.
     */
    private val chunkRetainedStore = E2eChunkRetainedStore(context)
    private val hdCancelStore by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.sync.ChunkRecoveryEntryPoint::class.java,
            ).hdTransferCancelStore()
        }.getOrElse { com.relay.sms.e2e.HdTransferCancelStore(context) }
    }

    /**
     * Carrier-blocking backoff (2026-12-11), built from the
     * context like the stores above: the pack chunk loop
     * checks it before every chunk. The store re-reads its
     * file on change, so this instance sees the receiver's
     * writes.
     */
    private val carrierBlockStore by lazy {
        com.relay.sms.system.carrier.CarrierBlockStore(context)
    }

    /**
     * A nameless pack assembled and waiting on the name field
     * ([InstallUiState.NeedsName]): held here, NOT installed, until
     * [confirmPackName] installs it under the chosen name or
     * [cancelPackName] drops it.
     */
    private var pendingNamePack: Pair<StickerPackImporter.AssembleResult.Ready, StickerPackInstallSource>? =
        null

    /**
     * The Telegram set name whose proxy download was
     * unavailable, retained while the convert-first guidance
     * is up ([InstallUiState.TelegramLink]) so the converted
     * ZIP chosen there installs with its Telegram source —
     * and can be sent on as its link — instead of landing as
     * an anonymous pack that only sends as a file.
     */
    private var pendingTelegramSetName: String? = null

    /**
     * The built-in Relay Mix pack's installed state (default
     * installed): removing it frees a Free pack slot, and
     * Discover's Relay Mix Install restores it locally.
     */
    private val builtinStore = BuiltinStickerPackStore(context)
    val builtinRelayMixInstalled: StateFlow<Boolean> = builtinStore.installed

    /** Relay Mix's drag-reordered spot (null = alphabetical). */
    val builtinRelayMixPosition: StateFlow<String?> = builtinStore.position

    /** Removes the built-in Relay Mix pack (reinstallable in Discover). */
    fun removeBuiltinRelayMix() {
        builtinStore.setInstalled(false)
    }

    /** Persists Relay Mix's dragged spot ("" = top, else pack above). */
    fun setBuiltinRelayMixPosition(afterPackId: String) {
        builtinStore.setPosition(afterPackId)
    }

    /** Discover tab: Relay's hosted catalog (null = not loaded yet). */
    private val _catalog = MutableStateFlow<CatalogUiState>(CatalogUiState.Idle)
    val catalog: StateFlow<CatalogUiState> = _catalog.asStateFlow()

    /**
     * Loads the hosted catalog; called when the Discover tab
     * opens. Already loaded (and not [force]) is a no-op —
     * reopening the tab never refetches; the on-disk cache
     * (24h, conditional revalidation after) keeps even a
     * cold load off the server. Retry passes [force] to
     * revalidate past the cache's freshness window.
     */
    fun loadCatalog(force: Boolean = false) {
        val current = _catalog.value
        if (current == CatalogUiState.Loading) return
        if (!force && current is CatalogUiState.Loaded) return
        viewModelScope.launch {
            _catalog.update { CatalogUiState.Loading }
            val packs = RelayStickerCatalog.fetchCatalog(context, force)
            _catalog.update {
                if (packs == null) CatalogUiState.Failed else CatalogUiState.Loaded(packs)
            }
        }
    }

    /**
     * Downloads and installs a catalog pack: Free (an existing
     * pack, not custom creation), counting toward the Free
     * 3-pack limit once installed like every other pack.
     * Relay Mix is the built-in pack: installing it only
     * restores the local installed state — its artwork ships
     * in the app, so there is no download and no server hit
     * beyond the cached catalog already on screen.
     */
    fun installCatalogPack(pack: RelayCatalogPack) {
        if (pack.slug == RELAY_MIX_SLUG) {
            val alreadyInstalled = builtinStore.installed.value
            builtinStore.setInstalled(true)
            _installState.update {
                InstallUiState.InstalledBuiltin(alreadyInstalled)
            }
            return
        }
        viewModelScope.launch {
            _catalog.update { state ->
                if (state is CatalogUiState.Loaded) {
                    state.copy(installingSlug = pack.slug)
                } else {
                    state
                }
            }
            _installState.update { InstallUiState.Working() }
            val bytes = RelayStickerCatalog.downloadPack(pack)
            if (bytes == null) {
                _installState.update {
                    InstallUiState.Rejected(
                        StickerPackRepository.InstallRejection.DOWNLOAD_FAILED,
                    )
                }
            } else {
                val assembled = withContext(io) {
                    importer.importZip(
                        bytes,
                        "${pack.slug}.zip",
                        relayCatalogSlug = pack.slug,
                    )
                }
                when (assembled) {
                    is StickerPackImporter.AssembleResult.Ready ->
                        installReady(assembled, StickerPackInstallSource.RELAY_CATALOG)
                    is StickerPackImporter.AssembleResult.Rejected ->
                        _installState.update { InstallUiState.Rejected(assembled.reason) }
                }
            }
            _catalog.update { state ->
                if (state is CatalogUiState.Loaded) {
                    state.copy(installingSlug = null)
                } else {
                    state
                }
            }
        }
    }

    fun resetInstallState() {
        pendingNamePack = null
        pendingTelegramSetName = null
        _installState.update { InstallUiState.Idle }
    }

    /** Completes a nameless pack's import under the name the user confirmed. */
    fun confirmPackName(name: String) {
        val (assembled, source) = pendingNamePack ?: return
        pendingNamePack = null
        viewModelScope.launch {
            _installState.update { InstallUiState.Working() }
            installReady(
                StickerPackImporter.AssembleResult.Ready(assembled.pack.withTitle(name)),
                source,
            )
        }
    }

    /** Aborts a nameless pack's import: nothing was installed, nothing to clean up. */
    fun cancelPackName() {
        pendingNamePack = null
        _installState.update { InstallUiState.Idle }
    }

    /**
     * Installs a `.zip` picked from storage as the user's own
     * pack (Relay / Signal / bare images): custom creation,
     * Pro only. A Telegram pack's converted ZIP goes through
     * [installTelegramPackZip] instead and stays Free.
     */
    fun installZip(zipBytes: ByteArray, zipFileName: String) {
        installFromAssembled(
            assemble = { importer.importZip(zipBytes, zipFileName) },
            source = StickerPackInstallSource.CUSTOM_CREATION,
        )
    }

    /**
     * Installs the converted ZIP chosen from the Telegram
     * link flow: an existing Telegram pack, Free, stamped
     * with the pending set name from the pasted link. Only
     * the Telegram guidance's own choose button calls this;
     * the generic Add-pack ZIP card is [installZip] (Pro).
     */
    fun installTelegramPackZip(zipBytes: ByteArray, zipFileName: String) {
        val setName = pendingTelegramSetName
        installFromAssembled(
            assemble = { importer.importZip(zipBytes, zipFileName, setName) },
            source = StickerPackInstallSource.TELEGRAM_LINK,
        )
    }

    /**
     * Installs a pack from a pasted link. Signal links download
     * from Signal's CDN; Telegram links download through
     * Relay's sticker proxy and yield
     * [InstallUiState.TelegramLink] (convert first, then import
     * the ZIP) only when the proxy is unavailable; anything
     * else yields [InstallUiState.Rejected] with
     * INVALID_MANIFEST.
     */
    fun installFromLink(rawText: String) {
        viewModelScope.launch {
            _installState.update { InstallUiState.Working() }
            when (val link = classifyPackLink(rawText)) {
                is PackLink.Signal -> {
                    when (val downloaded = signalDownloader.download(link.packId, link.packKeyHex)) {
                        is SignalStickerPackDownloader.DownloadResult.Ready ->
                            installOrPromptName(downloaded.assembled, StickerPackInstallSource.SIGNAL_LINK)
                        is SignalStickerPackDownloader.DownloadResult.Rejected ->
                            _installState.update { InstallUiState.Rejected(downloaded.reason) }
                    }
                }
                is PackLink.RelayCatalog -> {
                    // A Relay catalog / website link finishes in
                    // the same Pack added box (cover, title,
                    // count, View pack) as a Signal link —
                    // never a silent return to Idle (Kristin
                    // 2026-12-16, the 108-sticker website pack).
                    _installState.update { installCatalogLink(link.slug) }
                }
                is PackLink.Telegram -> {
                    val downloaded = telegramDownloader.download(link.setName) { done, total ->
                        _installState.update { InstallUiState.Working(done, total) }
                    }
                    when (downloaded) {
                        is TelegramStickerPackDownloader.DownloadResult.Ready -> {
                            val assembled = withContext(io) {
                                importer.importZip(
                                    downloaded.zipBytes,
                                    "${link.setName}.zip",
                                    link.setName,
                                )
                            }
                            when (assembled) {
                                is StickerPackImporter.AssembleResult.Ready ->
                                    installOrPromptName(
                                        assembled.withSkippedVideo(downloaded.skippedVideo),
                                        StickerPackInstallSource.TELEGRAM_LINK,
                                    )
                                is StickerPackImporter.AssembleResult.Rejected ->
                                    _installState.update { InstallUiState.Rejected(assembled.reason) }
                            }
                        }
                        TelegramStickerPackDownloader.DownloadResult.Unavailable -> {
                            pendingTelegramSetName = link.setName
                            _installState.update {
                                InstallUiState.TelegramLink(link.setName, link.url)
                            }
                        }
                        is TelegramStickerPackDownloader.DownloadResult.Rejected ->
                            _installState.update { InstallUiState.Rejected(downloaded.reason) }
                    }
                }
                PackLink.Unknown ->
                    _installState.update {
                        InstallUiState.Rejected(StickerPackRepository.InstallRejection.INVALID_MANIFEST)
                    }
            }
        }
    }

    /**
     * Installs loose images picked one by one (title +
     * per-image emoji from the UI): custom creation, Pro only.
     */
    fun installImages(
        images: Map<String, ByteArray>,
        title: String,
        author: String?,
        emojis: Map<String, String>,
    ) {
        installFromAssembled(
            assemble = { importer.assembleFromImages(images, title, author, emojis) },
            source = StickerPackInstallSource.CUSTOM_CREATION,
        )
    }

    /**
     * Installs a pack received from a friend (a Relay `.zip` shared
     * into Relay). NOT gated — free even after trial. The generic
     * Add-pack ZIP card always uses [installZip] (custom creation,
     * Pro); only a pack that arrived from a Relay user lands here.
     */
    fun installReceivedPack(zipBytes: ByteArray, zipFileName: String) {
        installFromAssembled(
            assemble = { importer.importZip(zipBytes, zipFileName) },
            source = StickerPackInstallSource.RECEIVED_PACK,
            // No install sheet is observing here, so no name field:
            // a received nameless pack keeps its derived title.
            promptForName = false,
        )
    }

    private fun installFromAssembled(
        assemble: () -> StickerPackImporter.AssembleResult,
        source: StickerPackInstallSource,
        promptForName: Boolean = true,
    ) {
        // Custom creation on Free refuses before any assembly
        // or name prompt (the manage screen gates the cards
        // too; this covers a downgrade mid-flow). The
        // repository enforces the same rule at install.
        if (!StickerPackAccessPolicy.canInstall(source, ProEntitlement.isPro)) {
            pendingNamePack = null
            _installState.update { InstallUiState.GateRefused }
            return
        }
        viewModelScope.launch {
            _installState.update { InstallUiState.Working() }
            val assembled = withContext(io) { assemble() }
            when (assembled) {
                is StickerPackImporter.AssembleResult.Ready ->
                    if (promptForName) {
                        installOrPromptName(assembled, source)
                    } else {
                        installReady(assembled, source)
                    }
                is StickerPackImporter.AssembleResult.Rejected ->
                    _installState.update { InstallUiState.Rejected(assembled.reason) }
            }
        }
    }

    /**
     * A pack with its own name installs as-is. A nameless pack
     * (derived title — a bare-image zip, a blank manifest title)
     * waits in [pendingNamePack] while the sheet shows the name
     * field prefilled with the derived title.
     */
    private suspend fun installOrPromptName(
        assembled: StickerPackImporter.AssembleResult.Ready,
        source: StickerPackInstallSource,
    ) {
        if (assembled.pack.titleIsDerived) {
            pendingNamePack = assembled to source
            _installState.update { InstallUiState.NeedsName(assembled.pack.pack.title, assembled.pack.importSummary) }
        } else {
            installReady(assembled, source)
        }
    }

    private suspend fun installReady(
        assembled: StickerPackImporter.AssembleResult.Ready,
        source: StickerPackInstallSource,
    ) {
        val result = installReadyResult(assembled, source)
        _installState.update {
            installUiState(result, assembled.pack.importSummary)
        }
    }

    private suspend fun installReadyResult(
        assembled: StickerPackImporter.AssembleResult.Ready,
        source: StickerPackInstallSource,
    ): StickerPackRepository.InstallResult = repository.installAssembledPack(
        pack = assembled.pack.pack,
        stickerBytes = assembled.pack.stickerBytes,
        source = source,
    )

    /**
     * Installs a pack file received from a Relay contact (the
     * install prompt in the thread). Ungated, like every received
     * pack. True when installed or already installed.
     */
    suspend fun installReceivedPackBytes(zipBytes: ByteArray): Boolean = withContext(io) {
        when (val assembled = importer.importZip(zipBytes, "sticker-pack.zip")) {
            is StickerPackImporter.AssembleResult.Ready -> when (
                installReadyResult(assembled, StickerPackInstallSource.RECEIVED_PACK)
            ) {
                is StickerPackRepository.InstallResult.Installed,
                is StickerPackRepository.InstallResult.AlreadyInstalled,
                -> true
                else -> false
            }
            is StickerPackImporter.AssembleResult.Rejected -> false
        }
    }

    /**
     * Installs a Signal pack from a link received from a Relay
     * contact (the install prompt in the thread). Ungated. True
     * when installed or already installed.
     */
    suspend fun installReceivedSignalLink(link: PackLink.Signal): Boolean =
        when (val downloaded = signalDownloader.download(link.packId, link.packKeyHex)) {
            is SignalStickerPackDownloader.DownloadResult.Ready -> when (
                installReadyResult(downloaded.assembled, StickerPackInstallSource.RECEIVED_PACK)
            ) {
                is StickerPackRepository.InstallResult.Installed,
                is StickerPackRepository.InstallResult.AlreadyInstalled,
                -> true
                else -> false
            }
            is SignalStickerPackDownloader.DownloadResult.Rejected -> false
        }

    /**
     * Installs a Telegram pack from a link received from a
     * Relay contact (the pack card / install prompt in the
     * thread): proxy download, then the received-pack path.
     * Ungated. True when installed or already installed;
     * false — honestly, with no chunk request — when the
     * proxy is unavailable or refuses the pack.
     */
    suspend fun installReceivedTelegramLink(link: PackLink.Telegram): Boolean =
        when (val downloaded = telegramDownloader.download(link.setName)) {
            is TelegramStickerPackDownloader.DownloadResult.Ready -> {
                val assembled = withContext(io) {
                    importer.importZip(
                        downloaded.zipBytes,
                        "${link.setName}.zip",
                        link.setName,
                    )
                }
                when (assembled) {
                    is StickerPackImporter.AssembleResult.Ready -> when (
                        installReadyResult(
                            assembled,
                            StickerPackInstallSource.RECEIVED_PACK,
                        )
                    ) {
                        is StickerPackRepository.InstallResult.Installed,
                        is StickerPackRepository.InstallResult.AlreadyInstalled,
                        -> true
                        else -> false
                    }
                    is StickerPackImporter.AssembleResult.Rejected -> false
                }
            }
            else -> false
        }

    /**
     * Installs a Relay-hosted catalog pack a contact sent as
     * its one-message URL: fetch the catalog (forced — the
     * pack may be newer than the 24 h cache), download the
     * slug's pack, install through the catalog path. Relay
     * Mix restores locally with no download. A received pack
     * is Free, like every received pack.
     */
    /**
     * The catalog-link install as a completion state, so a
     * pasted / deep-linked Relay pack ends in the same Pack
     * added box as a Signal link. Download and assembly
     * failures keep their honest rejection reason.
     */
    suspend fun installCatalogLink(slug: String): InstallUiState {
        if (slug == RELAY_MIX_SLUG) {
            val alreadyInstalled = builtinStore.installed.value
            builtinStore.setInstalled(true)
            return InstallUiState.InstalledBuiltin(alreadyInstalled)
        }
        val catalogPack = RelayStickerCatalog.fetchCatalog(context, force = true)
            ?.firstOrNull { it.slug == slug }
            ?: RelayStickerCatalog.fetchPack(slug)
            ?: return InstallUiState.Rejected(
                StickerPackRepository.InstallRejection.DOWNLOAD_FAILED,
            )
        val bytes = RelayStickerCatalog.downloadPack(catalogPack)
            ?: return InstallUiState.Rejected(
                StickerPackRepository.InstallRejection.DOWNLOAD_FAILED,
            )
        val assembled = withContext(io) {
            importer.importZip(
                bytes,
                "${catalogPack.slug}.zip",
                relayCatalogSlug = catalogPack.slug,
            )
        }
        return when (assembled) {
            is StickerPackImporter.AssembleResult.Ready -> installUiState(
                installReadyResult(
                    assembled,
                    StickerPackInstallSource.RECEIVED_PACK,
                ),
                assembled.pack.importSummary,
            )
            is StickerPackImporter.AssembleResult.Rejected ->
                InstallUiState.Rejected(assembled.reason)
        }
    }

    /**
     * The catalog slug for [pack] when it is a Relay-hosted
     * pack: the slug stored at install time first, then —
     * for packs installed before slugs were stored — a
     * unique-title catalog match (the identity Discover's
     * Installed state already uses), or null for a custom
     * pack. Relay Mix is the built-in catalog pack. A stale
     * catalog revalidates; offline reads the cache; no match
     * keeps the file send.
     */
    private suspend fun catalogSlugFor(pack: StickerPack): String? {
        validRelayCatalogSlug(pack.relayCatalogSlug)?.let { return it }
        if (pack.title.equals(RELAY_MIX_TITLE, ignoreCase = true)) {
            return RELAY_MIX_SLUG
        }
        val matches = RelayStickerCatalog.fetchCatalog(context)
            ?.filter { it.title.equals(pack.title, ignoreCase = true) }
            .orEmpty()
        return matches.singleOrNull()?.slug
    }

    /**
     * The send-to-contact choices: every contact (plus encrypted
     * peers who are not saved contacts), Relay contacts first.
     * Only [RelayContactChoice.isRelay] rows are selectable — a
     * pack is only ever sent Relay-to-Relay.
     */
    suspend fun loadSendChoices(): List<RelayContactChoice> = withContext(io) {
        val peers = runCatching { peerRepository.allPeers() }.getOrDefault(emptyList())
        val relayAddresses = peers
            .filter { it.state == E2ePeerState.ENCRYPTED }
            .map { it.address.canonicalPhone() }
            .toSet()
        val choices = linkedMapOf<String, RelayContactChoice>()
        val contacts = runCatching { contactRepository.listAll() }.getOrDefault(emptyList())
        for (contact in contacts) {
            for (phone in contact.phones) {
                val canonical = phone.raw.canonicalPhone()
                if (canonical.isEmpty() || canonical in choices) continue
                choices[canonical] = RelayContactChoice(
                    name = contact.displayName?.takeIf { it.isNotBlank() } ?: phone.raw,
                    address = phone.raw,
                    isRelay = canonical in relayAddresses,
                )
            }
        }
        for (peer in peers) {
            val canonical = peer.address.canonicalPhone()
            if (peer.state == E2ePeerState.ENCRYPTED && canonical !in choices) {
                choices[canonical] = RelayContactChoice(
                    name = peer.address,
                    address = peer.address,
                    isRelay = true,
                )
            }
        }
        choices.values.sortedWith(
            compareByDescending<RelayContactChoice> { it.isRelay }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
        )
    }

    /**
     * How many messages sending [pack] takes: 1 for a catalog,
     * Signal or Telegram link, the chunk count for a custom
     * pack file, null when the pack file is too large to send
     * at all.
     */
    suspend fun packSendMessageCount(pack: StickerPack): Int? {
        if (pack.signalPackKey != null ||
            validTelegramSetName(pack.telegramSetName) != null ||
            catalogSlugFor(pack) != null
        ) {
            return 1
        }
        return withContext(io) {
            repository.exportPackZip(pack.id)?.let { splitStickerPackZip(it)?.size }
        }
    }

    /**
     * True when a carrier-blocking notice landed recently
     * enough that a multi-message pack burst could re-trip
     * it (Kristin 2026-12-15: texting again one day, blocked
     * again by a pack send the next). The send picker warns
     * in its confirm dialog; ordinary text/HD is untouched.
     */
    fun packSendCarrierRisk(): Boolean = carrierBlockStore.hadRecentNotice()

    /**
     * Sends [pack] to a Relay contact: a catalog, Signal-origin
     * or Telegram-origin pack as its name plus internal install
     * link in ONE message (rendered as a pack card, never as a
     * visible URL), a custom pack as its zip file in numbered
     * chunk messages (see StickerPackOffer). Only a pack with
     * no link source at all travels as a file.
     */
    suspend fun sendPackTo(pack: StickerPack, choice: RelayContactChoice): PackSendResult {
        if (!choice.isRelay) return PackSendResult.Failed
        val conversation = when (
            val created = conversationRepository.findOrCreate(
                listOf(PhoneAddress.of(choice.address)),
            )
        ) {
            is Outcome.Success -> created.value
            is Outcome.Failure -> return PackSendResult.Failed
        }
        val recipients = listOf(PhoneAddress.of(choice.address))
        // A Relay-hosted pack travels as its one-message
        // catalog URL, never as a multi-MMS file burst
        // (Kristin 2026-12-15: 8 pack messages re-tripped
        // her carrier block).
        val catalogSlug = catalogSlugFor(pack)
        val signalKey = pack.signalPackKey
        val telegramSetName = validTelegramSetName(pack.telegramSetName)
        val oneMessageText = when {
            catalogSlug != null -> relayCatalogPackMessage(pack.title, catalogSlug)
            signalKey != null -> signalPackMessage(pack.title, pack.id, signalKey)
            telegramSetName != null -> telegramPackMessage(pack.title, telegramSetName)
            else -> null
        }
        return if (oneMessageText != null) {
            val outcome = envoyer.invoke(
                recipients,
                oneMessageText,
                conversationId = conversation.id,
            )
            if (outcome is Outcome.Success) PackSendResult.Sent else PackSendResult.Failed
        } else {
            sendPackFile(pack, recipients, conversation.id)
        }
    }

    /** Sends a custom pack's zip as chunk attachments, one message per chunk. */
    private suspend fun sendPackFile(
        pack: StickerPack,
        recipients: List<PhoneAddress>,
        conversationId: Long,
    ): PackSendResult = withContext(io) {
        val zipBytes = repository.exportPackZip(pack.id) ?: return@withContext PackSendResult.Failed
        val chunks = splitStickerPackZip(zipBytes) ?: return@withContext PackSendResult.TooLarge
        // A multi-message pack is bulk MMS, not an ordinary
        // user send: while the carrier cooldown runs it would
        // only collect fresh blocking notices, so it waits
        // for Carrier-safe to lift. One-message packs and
        // Signal links still go; text/HD is never gated here.
        if (chunks.size > 1 && carrierBlockStore.isAutomaticBlocked()) {
            return@withContext PackSendResult.CarrierPaused
        }
        val transferId = UUID.randomUUID().toString().replace("-", "")
        // A fresh notice mid-dispatch stops remaining chunks.
        val carrierNoticeAtStart = carrierBlockStore.lastNoticeAt()
        // Sender retention, like chunked HD media / stickers in
        // the thread: keep the pack source durably before
        // dispatch so a peer's missing-chunk request re-sends
        // only the lost indices under this transfer id.
        chunkRetainedStore.retain(
            transferId = transferId,
            kind = E2eChunkRequest.KIND_PACK,
            extension = "zip",
            bytes = zipBytes,
            addresses = recipients.map { it.raw },
            total = chunks.size,
            conversationId = conversationId,
        )
        val dir = File(context.cacheDir, "sticker_pack_send/$transferId").apply { mkdirs() }
        try {
            for ((index, chunk) in chunks.withIndex()) {
                // Cancelled from the pack card: remaining chunks
                // never go out.
                if (hdCancelStore.isCancelled(transferId)) {
                    return@withContext PackSendResult.Failed
                }
                if (carrierBlockStore.lastNoticeAt() > carrierNoticeAtStart) {
                    return@withContext PackSendResult.Failed
                }
                // Pack chunks pace far slower than HD chunks:
                // pure bulk, no urgency (see PACK_CHUNK_PACING_MS).
                val chunkPermit = com.relay.sms.system.carrier
                    .CarrierBlockStore.paceChunkSend(
                        com.relay.sms.system.carrier.CarrierBlockStore
                            .PACK_CHUNK_PACING_MS,
                    )
                if (hdCancelStore.isCancelled(transferId)) {
                    chunkPermit.release()
                    return@withContext PackSendResult.Failed
                }
                val name = stickerPackChunkFileName(transferId, index + 1, chunks.size)
                val file = File(dir, name)
                file.outputStream().use { it.write(chunk) }
                val outcome = envoyer.invoke(
                    recipients,
                    "",
                    attachments = listOf(
                        SendMediaMmsUseCase.AttachmentPayload(
                            file = file,
                            mimeType = "application/octet-stream",
                            displayName = name,
                        ),
                    ),
                    conversationId = conversationId,
                )
                when (outcome) {
                    is Outcome.Success -> chunkPermit.bind(outcome.value.dispatched)
                    is Outcome.Failure -> chunkPermit.release()
                }
                if (outcome is Outcome.Failure) return@withContext PackSendResult.Failed
            }
            PackSendResult.Sent
        } finally {
            runCatching { dir.deleteRecursively() }
        }
    }

    /** Removes a pack (rows + files); already-sent stickers are unaffected. */
    fun removePack(id: String) {
        viewModelScope.launch { repository.removePack(id) }
    }

    /** Persists the drag-reordered pack order (overrides alphabetical). */
    fun reorderPacks(orderedIds: List<String>) {
        viewModelScope.launch { repository.reorderPacks(orderedIds) }
    }

    /**
     * Activates/deactivates a pack (Free: 3 active, swap by
     * deactivating one first). The active set syncs to linked
     * devices and desktop; nothing is ever deleted.
     */
    fun setPackActive(id: String, active: Boolean) {
        viewModelScope.launch { repository.setPackActive(id, active) }
    }

    /** Renames a pack; the new title syncs like other pack metadata. */
    fun renamePack(id: String, title: String) {
        viewModelScope.launch { repository.renamePack(id, title) }
    }

    /**
     * Exports a pack as a `.zip` for the OS share sheet (never gated).
     * The zip is written to `cacheDir/sticker_share/` and served
     * through the FileProvider `sticker_share` cache-path entry.
     * Used by the pack detail screen's share-to-other-apps button;
     * the pack menu's Share goes to the Relay-contact picker instead.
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

/**
 * One conflicted pack as the UI presents it: the local pack,
 * the queued resolution when the user already chose replace,
 * whether the one-time prompt already showed, and the exact
 * title keep-both would install under.
 */
data class StickerPackConflictUi(
    val pack: StickerPack,
    val resolution: StickerPackConflictResolution?,
    val prompted: Boolean,
    val keepBothTitle: String,
)

/** One install result as the completion-box UI state. */
private fun installUiState(
    result: StickerPackRepository.InstallResult,
    summary: StickerImportSummary = StickerImportSummary(),
): InstallUiState = when (result) {
    is StickerPackRepository.InstallResult.Installed ->
        InstallUiState.Installed(result.pack, summary)
    is StickerPackRepository.InstallResult.AlreadyInstalled ->
        InstallUiState.AlreadyInstalled(result.pack)
    is StickerPackRepository.InstallResult.Rejected ->
        InstallUiState.Rejected(result.reason)
    StickerPackRepository.InstallResult.GateRefused ->
        InstallUiState.GateRefused
}

/** The install flow's UI state, observed by the install sheet. */
sealed interface InstallUiState {
    data object Idle : InstallUiState

    /**
     * Installing. A batched Telegram download reports
     * [downloaded] of [total] stickers as batches land;
     * every other path leaves both null (plain spinner).
     */
    data class Working(
        val downloaded: Int? = null,
        val total: Int? = null,
    ) : InstallUiState

    /**
     * The pack has no name of its own: show the name field
     * prefilled with [suggestedName] (the derived title) and wait
     * for [StickerPackViewModel.confirmPackName] /
     * [StickerPackViewModel.cancelPackName]. Nothing is installed yet.
     */
    data class NeedsName(
        val suggestedName: String,
        val summary: StickerImportSummary = StickerImportSummary(),
    ) : InstallUiState
    data class Installed(
        val pack: StickerPack,
        val summary: StickerImportSummary = StickerImportSummary(),
    ) : InstallUiState
    data class AlreadyInstalled(val pack: StickerPack) : InstallUiState

    /**
     * The built-in Relay Mix was restored from Discover or a
     * catalog link: the same Pack added box, with the
     * built-in cover/title/count and View landing on the
     * Installed tab (it has no pack files to open).
     */
    data class InstalledBuiltin(
        val alreadyInstalled: Boolean = false,
    ) : InstallUiState
    data class Rejected(val reason: StickerPackRepository.InstallRejection) : InstallUiState

    /** Custom-pack creation refused on Free: Pro only. */
    data object GateRefused : InstallUiState

    /**
     * A Telegram link whose proxy download is unavailable:
     * convert-first guidance, with [setName] retained so the
     * converted ZIP installs as that Telegram pack.
     */
    data class TelegramLink(val setName: String, val url: String) : InstallUiState
}

/** The Discover tab's catalog state. */
sealed interface CatalogUiState {
    data object Idle : CatalogUiState
    data object Loading : CatalogUiState
    data object Failed : CatalogUiState
    data class Loaded(
        val packs: List<RelayCatalogPack>,
        val installingSlug: String? = null,
    ) : CatalogUiState
}

/** One row of the Relay-only send picker. */
data class RelayContactChoice(
    val name: String,
    val address: String,
    /** True only for a known Relay (encrypted) peer — the only selectable rows. */
    val isRelay: Boolean,
)

/** Outcome of sending a pack to a Relay contact. */
sealed interface PackSendResult {
    data object Sent : PackSendResult
    data object TooLarge : PackSendResult
    data object Failed : PackSendResult

    /** Multi-message pack held while the carrier cooldown runs. */
    data object CarrierPaused : PackSendResult
}

/**
 * This assembled pack with the proxy's skipped video stickers
 * folded into its import summary, so the Pack added box says
 * how many were left out instead of silently importing fewer.
 */
private fun StickerPackImporter.AssembleResult.Ready.withSkippedVideo(
    skippedVideo: Int,
): StickerPackImporter.AssembleResult.Ready {
    if (skippedVideo <= 0) return this
    val summary = pack.importSummary
    return copy(
        pack = pack.copy(
            importSummary = summary.copy(
                kept = if (summary.kept > 0) summary.kept else pack.pack.stickerCount,
                skipped = summary.skipped + List(skippedVideo) {
                    StickerImportSummary.SkippedSticker(
                        name = "video",
                        reason = "video stickers aren't supported yet",
                    )
                },
            ),
        ),
    )
}
