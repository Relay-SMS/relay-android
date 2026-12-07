/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.R
import com.relay.sms.core.ext.oneShotEvents
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.data.voice.VoiceRecorder
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.clientmode.ClientSendGateway
import com.relay.sms.domain.clientmode.NoOpClientSendGateway
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.NOTE_TITLE_MAX_LENGTH
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.domain.notes.NoteAttachmentResolver
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.MapsProvider
import com.relay.sms.domain.usecase.ExportNotePdfUseCase
import com.relay.sms.sync.client.ClientDownloadState
import com.relay.sms.ui.components.AttachmentKind
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import kotlin.jvm.JvmSuppressWildcards

/**
 * Notes — the ViewModel for one note's thread.
 *
 * It mirrors [ThreadViewModel]'s shape (bounded message window +
 * load-older paging, draft persistence, staged attachments, voice
 * recording + playback, PDF export) but talks ONLY to the note
 * repository: nothing here touches the SMS paths — no
 * `EnvoyerMessageUseCase`, no `SmsSender`, no `OutgoingMessageMirror`.
 * Saving an entry is a local Room insert + encrypted attachment
 * writes, and the repository updates the list preview.
 *
 * Plaintext discipline: staged files live in `cacheDir/notes_outgoing`
 * (the user's own picks, not yet encrypted — the same staging the
 * thread uses for outgoing MMS) and are deleted after the save, win
 * or lose. Decrypted playback files are tracked and released (see
 * [registerExternalPlaybackFile] and [onCleared]).
 *
 * Round 36 phase 2 — client mode: the thread works off the mirror.
 * [save] sends via the gateway ([ClientSendGateway.saveNoteMessage],
 * awaited — the draft + staged files stay until it answers, so a
 * failed save keeps them for a retry), the pin / archive / rename /
 * edit / delete actions route through the repository (which frames
 * them to the hub), and note attachment downloads flow through the
 * downloader ([noteDownloads], reached via the entry point like
 * [ThreadViewModel]).
 */
@HiltViewModel
class NoteThreadViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val noteRepo: NoteRepository,
    /**
     * Public: the screen hands it to the message items and the
     * details panel, which decrypt previews through it (the VM
     * itself only uses it for playback + save-a-copy).
     */
    val resolver: NoteAttachmentResolver,
    private val exportPdf: ExportNotePdfUseCase,
    private val voiceRecorder: VoiceRecorder,
    private val playbackController: VoicePlaybackController,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
    /** Round 36 phase 2 — the client-mode send seam (a no-op in hub mode). */
    private val sendGateway: ClientSendGateway = NoOpClientSendGateway,
    /**
     * Round 57 — the pending share, for share-into-note (see
     * [consumeIncomingShareIfAny]). Nullable with a null default
     * so the existing note-thread tests — which construct the
     * ViewModel by hand — keep compiling untouched; Hilt always
     * provides the real holder.
     */
    private val incomingShare: com.relay.sms.system.share.IncomingShareHolder? = null,
    /**
     * Round 60 (k) — the maps provider for smart actions in notes
     * (the same source [ThreadViewModel] reads). Nullable with a
     * null default so the existing note-thread tests — which
     * construct the ViewModel by hand — keep compiling untouched;
     * Hilt always provides the real repository. With no settings
     * the provider stays SYSTEM_DEFAULT and the provider prompt
     * never shows (tests).
     */
    private val settings: AppSettingsSource? = null,
    /**
     * Round 62 — how a decrypted forward file becomes a share
     * URI. Default is the app FileProvider (same standard as
     * [ThreadViewModel.stageForward]); the lambda exists so
     * plain-JVM tests can stub the URI (`FileProvider.getUriForFile`
     * needs the Android framework). Hilt provides the binding
     * ([com.relay.sms.di.NoteForwardModule]); the default is only
     * for hand-constructed tests — Dagger ignores Kotlin defaults
     * and needs a binding for every constructor parameter. The
     * `@JvmSuppressWildcards` is load-bearing: Kotlin emits a
     * function-type property as `Function2<? super …>` and Dagger
     * treats that as a different key from the invariant binding.
     */
    private val forwardUriForFile: @JvmSuppressWildcards (Context, File) -> Uri = { ctx, file ->
        androidx.core.content.FileProvider.getUriForFile(
            ctx,
            "${ctx.packageName}.fileprovider",
            file,
        )
    },
) : ViewModel() {

    val noteId: Long = savedStateHandle.get<Long>("noteId") ?: -1L

    /** Staged attachment awaiting the save: a plaintext staging file + its metadata. */
    data class PendingNoteAttachment(
        /** Absolute path of the staging file in `cacheDir/notes_outgoing`. */
        val path: String,
        val mimeType: String,
        val fileName: String?,
        val sizeBytes: Long,
        /** Voice clips only: the recorded duration, stored with the attachment. */
        val durationMs: Long? = null,
    )

    sealed interface VoiceState {
        data object Idle : VoiceState

        /** Recording in progress; [elapsedMs] drives the recording strip. */
        data class Recording(val elapsedMs: Long) : VoiceState
    }

    data class UiState(
        val note: Note? = null,
        /** True until the first note emission lands (the screen pops only after that). */
        val isLoading: Boolean = true,
        /** The tail window, oldest first. */
        val messages: List<NoteMessage> = emptyList(),
        val totalCount: Int = 0,
        val hasMore: Boolean = false,
        val isLoadingOlder: Boolean = false,
        val draft: String = "",
        val pendingAttachments: List<PendingNoteAttachment> = emptyList(),
        val voiceState: VoiceState = VoiceState.Idle,
        val isSaving: Boolean = false,
        val isExporting: Boolean = false,
        /**
         * The note's attachments with their message's date and body
         * attached (the details panel groups and filters on them).
         */
        val panelAttachments: List<Attachment> = emptyList(),
        /** Round 36 phase 2 — true when this device is a linked client (checked once in init). */
        val isClientMode: Boolean = false,
        /** Round 36 phase 2 — client mode: the note download states, keyed by local attachment id. */
        val noteDownloads: Map<Long, ClientDownloadState> = emptyMap(),
        /**
         * Round 60 (k) — the preferred maps provider for smart
         * actions, mirrored from the settings like
         * [ThreadViewModel]'s, so a Get-directions tap in a note
         * opens the same provider as the thread — and the
         * first-map-tap sheet appears here too.
         */
        val mapsProvider: MapsProvider = MapsProvider.SYSTEM_DEFAULT,
        /** Round 60 (k) — whether the provider prompt has been shown (or a provider picked). */
        val mapsProviderAsked: Boolean = false,
        /** Privacy toggle for link preview fetching/rendering. */
        val linkPreviewsEnabled: Boolean = true,
        /**
         * Round 63 — the pinned entry when it sits outside the loaded
         * tail window (the banner's fallback copy, mirroring
         * `ThreadViewModel`'s `pinnedOutsideWindow`). Null when
         * nothing is pinned or the entry is in the window.
         */
        val pinnedOutsideWindow: NoteMessage? = null,
    ) {
        /** PDF export needs at least one entry. */
        val canExport: Boolean get() = messages.isNotEmpty()
    }

    sealed interface Event {
        data class ShowSnackbar(val message: String, val isError: Boolean = false) : Event

        /**
         * The PDF is ready: [shareUri] is the opaque `content://`
         * string from the exporter (the domain stays Android-free);
         * the screen re-parses it into a `Uri` for the share intent.
         */
        data class PdfReady(val shareUri: String, val pages: Int) : Event

        /** The note was deleted (from the panel): the screen pops. */
        data object NoteDeleted : Event
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Round 71 item 18 — the note reply arming ([NoteReplyController]):
     * the composer shows the reply chip while a target is armed,
     * and the next save quotes it. Held outside the ViewModel's
     * own function list so the class stays under Detekt's
     * TooManyFunctions and LargeClass thresholds.
     */
    val reply = NoteReplyController()

    private val _events = oneShotEvents<Event>()
    val events = _events

    /** The playback controller's state (the audio bubbles read it via a lambda). */
    val playbackState: StateFlow<VoicePlaybackController.PlaybackState> get() = voice.playbackState

    /** The tail-window limit: 50 first, +200 per "load older" (same as the thread). */
    private val tailLimit = MutableStateFlow(INITIAL_WINDOW_SIZE)

    /** The draft seeds once from `note.draft`; later note emissions must not clobber typing. */
    private var draftSeeded = false

    /**
     * Bumped on every [updateDraft]. [save] captures it before the
     * insert and clears the draft only if it is unchanged after —
     * typing during the save keeps the new text instead of losing it.
     */
    private var draftRevision = 0

    /**
     * Extracted helpers — voice recording + playback
     * ([NoteVoiceController]), attachment staging
     * ([NoteAttachmentStaging]), the save path ([NoteSaveHandler]),
     * pin handling ([NotePinController]) and the maps provider
     * ([NoteMapsProvider]) — so this class stays under Detekt's
     * LargeClass (600 LOC) threshold. The ViewModel keeps thin
     * delegates below so callers (the screen, tests) do not change.
     */
    private val voice = NoteVoiceController(
        scope = viewModelScope,
        context = context,
        io = io,
        voiceRecorder = voiceRecorder,
        playbackController = playbackController,
        resolver = resolver,
        voiceState = { _state.value.voiceState },
        onVoiceState = { _state.update { state -> state.copy(voiceState = it) } },
        onVoiceClipStaged = {
            _state.update { state -> state.copy(pendingAttachments = state.pendingAttachments + it) }
        },
        emitEvent = { _events.tryEmit(it) },
    )

    private val staging = NoteAttachmentStaging(
        scope = viewModelScope,
        context = context,
        io = io,
        resolver = resolver,
        hasNote = { _state.value.note != null },
        onStaged = { _state.update { state -> state.copy(pendingAttachments = state.pendingAttachments + it) } },
        onRemoved = { path ->
            _state.update { state ->
                state.copy(pendingAttachments = state.pendingAttachments.filterNot { a -> a.path == path })
            }
        },
        emitEvent = { _events.tryEmit(it) },
    )

    private val saveHandler = NoteSaveHandler(
        scope = viewModelScope,
        context = context,
        io = io,
        noteId = noteId,
        noteRepo = noteRepo,
        sendGateway = sendGateway,
        reply = reply,
        state = _state,
        draftRevision = { draftRevision },
        emitEvent = { _events.tryEmit(it) },
    )

    private val pin = NotePinController(
        scope = viewModelScope,
        noteId = noteId,
        noteRepo = noteRepo,
        state = _state,
        onWidenWindow = { tailLimit.value = maxOf(tailLimit.value, _state.value.totalCount) },
    )

    private val maps = NoteMapsProvider(
        scope = viewModelScope,
        settings = settings,
        onMapsState = { provider, asked ->
            _state.update { it.copy(mapsProvider = provider, mapsProviderAsked = asked) }
        },
    )

    init {
        viewModelScope.launch {
            noteRepo.observeNote(noteId).collect { note ->
                if (!draftSeeded) {
                    draftSeeded = true
                    _state.update {
                        it.copy(
                            note = note,
                            isLoading = false,
                            draft = note?.draft ?: "",
                            pinnedOutsideWindow = if (note?.pinnedMessageId == null) {
                                null
                            } else {
                                it.pinnedOutsideWindow
                            },
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            note = note,
                            isLoading = false,
                            pinnedOutsideWindow = if (note?.pinnedMessageId == null) {
                                null
                            } else {
                                it.pinnedOutsideWindow
                            },
                        )
                    }
                }
                // Round 63 — resolve the pinned entry when the pin
                // changes (see [NotePinController.onNoteObserved]).
                pin.onNoteObserved(note)
            }
        }
        viewModelScope.launch {
            noteRepo.observeMessagesWindow(noteId, tailLimit).collect { window ->
                _state.update {
                    it.copy(
                        messages = window.messages,
                        totalCount = window.totalCount,
                        hasMore = window.hasMore,
                        isLoadingOlder = window.hasMore && window.messages.size < tailLimit.value,
                    )
                }
            }
        }
        // The details panel's attachments: the repository's
        // `Attachment` rows carry no message date/body (those are
        // populated only by the media queries), so pair each
        // attachment with its message here — the panel groups by date
        // and filters stickers on the body. Newest first, like the
        // conversation media queries: `groupByDetailsDate` keeps the
        // input order inside a group.
        viewModelScope.launch {
            noteRepo.observeMessages(noteId).collect { messages ->
                val paired = messages.asReversed().flatMap { msg ->
                    msg.attachments.map { it.copy(messageDate = msg.date, messageBody = msg.body) }
                }
                _state.update { it.copy(panelAttachments = paired) }
            }
        }
        // Round 36 phase 2 — client mode: the mode is checked once
        // (it cannot change while this screen is open — a mode
        // switch restarts the app), and the note download states
        // flow in from the downloader (a missing downloader leaves
        // the map empty, like ThreadViewModel).
        viewModelScope.launch {
            _state.update { it.copy(isClientMode = sendGateway.isClientMode()) }
        }
        viewModelScope.launch {
            val downloader = runCatching { clientAttachmentDownloader() }.getOrNull() ?: return@launch
            downloader.noteStates.collect { states ->
                _state.update { it.copy(noteDownloads = states) }
            }
        }
        // Round 57 — share-into-note: a share posted while the user
        // picked this note (new or existing) is consumed once the
        // note hydrates, below.
        consumeIncomingShareIfAny()
        // Round 60 (k) — the maps provider, from the same settings
        // snapshot the thread reads (no settings in tests → the
        // defaults above stand).
        maps.observeSettings()
        settings?.let { source ->
            viewModelScope.launch {
                source.state.collect { snapshot ->
                    _state.update {
                        it.copy(
                            linkPreviewsEnabled =
                            snapshot.conversations.linkPreviewsEnabled,
                        )
                    }
                }
            }
        }
    }

    /** Widens the tail window by one page (the "load older" row). */
    fun loadOlder() {
        if (!_state.value.hasMore) return
        tailLimit.value += PAGE_SIZE
    }

    /** Persists the draft on every keystroke (see [ThreadViewModel.updateDraft]). */
    fun updateDraft(text: String) {
        draftRevision++
        _state.update { it.copy(draft = text) }
        viewModelScope.launch { noteRepo.setDraft(noteId, text.ifBlank { null }) }
    }

    /**
     * Round 57 — share-into-note: consumes a pending share posted
     * to [com.relay.sms.system.share.IncomingShareHolder] while
     * the user picked this note — a NEW note (the share waited in
     * the holder through the naming step) or an EXISTING one (the
     * "Select note" row on the compose screen). Mirrors
     * [com.relay.sms.ui.screens.thread.ThreadViewModel]'s
     * `consumeIncomingShareIfAny`:
     *
     *  - the shared TEXT pre-fills the draft (merged with any
     *    existing draft, like the thread does);
     *  - the first shared URI stages through the standard
     *    [onAttachmentPicked] path — so [save] carries it through
     *    the encrypted envelope ([noteRepo.addAttachment]), never
     *    as a bare URI.
     *
     * Before this, a share into a new note lost the image: the
     * note thread never read the holder, and the pending sat there
     * until its TTL expired. A note opened with no pending share
     * consumes nothing. Waits for hydration (bounded, 5 s) so
     * [onAttachmentPicked] does not early-return on a null note
     * and void the share — the same Z3 race the thread guards.
     */
    private fun consumeIncomingShareIfAny() {
        val holder = incomingShare ?: return
        viewModelScope.launch {
            // Bounded wait: if the note never hydrates (deleted
            // concurrently), abandon rather than leak the holder.
            val hydrated = withTimeoutOrNull(5_000L) {
                _state.first { it.note != null }
            }
            if (hydrated == null) {
                Timber.w("consumeIncomingShareIfAny: note never hydrated, share ignored")
                return@launch
            }
            val pending = holder.consume() ?: return@launch
            // 1) Text → draft. Round 56 parity with the thread:
            // added to an existing draft instead of ignored.
            if (!pending.text.isNullOrBlank()) {
                val existing = _state.value.draft
                val merged = if (existing.isBlank()) {
                    pending.text
                } else {
                    "$existing\n${pending.text}"
                }
                updateDraft(merged)
            }
            // 2) First URI → staged attachment via the standard
            // pipeline (same kind mapping as the thread; later URIs
            // of a multi-share are ignored this release, as there).
            val firstUri = pending.uris.firstOrNull() ?: return@launch
            val kind = when {
                pending.mimeType?.startsWith("image/") == true ->
                    AttachmentKind.PHOTO
                pending.mimeType?.startsWith("video/") == true ->
                    AttachmentKind.VIDEO
                pending.mimeType == "text/x-vcard" || pending.mimeType == "text/vcard" ->
                    AttachmentKind.CONTACT
                else -> AttachmentKind.FILE
            }
            onAttachmentPicked(firstUri, kind)
        }
    }

    fun save() = saveHandler.save()

    /** Deletes one entry (its attachment rows + files cascade in the repository). */
    fun deleteMessage(messageId: Long) {
        viewModelScope.launch { noteRepo.deleteMessage(messageId) }
    }

    fun toggleNotePin() = pin.toggleNotePin()

    val pinJumpTarget: StateFlow<Long?> get() = pin.pinJumpTarget

    fun clearPinJumpTarget() = pin.clearPinJumpTarget()

    fun togglePinnedMessage(messageId: Long) = pin.togglePinnedMessage(messageId)

    fun jumpToPinnedMessage() = pin.jumpToPinnedMessage()

    /**
     * Round 60 (h) — stages one entry for forwarding to a
     * conversation. Text first; a media entry forwards its first
     * attachment too (round 62 — image notes showed no Forward at
     * all because the entry has no text to stage).
     *
     * A note attachment's `localUri` points at an ENCRYPTED file,
     * so it is decrypted first ([NoteAttachmentResolver
     * .decryptToPlaybackFile]) and the plaintext temp file is what
     * gets staged — staging the encrypted file would forward
     * ciphertext. The temp file is deliberately NOT registered for
     * release on clear: the destination thread pops this screen
     * (which would wipe it) BEFORE it consumes the payload — the
     * destination copies it within seconds via `onAttachmentPicked`,
     * and the resolver's 24 h stale purge is the backstop, the same
     * transient-plaintext profile as a playback file. A decrypt
     * failure stages text only (or nothing, when there is no text
     * either) — a forward that cannot be read must not send
     * ciphertext.
     *
     * Suspend: the decrypt is IO, and the caller awaits it BEFORE
     * navigating so the payload is in the holder when the
     * destination thread consumes it.
     */
    suspend fun stageForward(noteMessage: NoteMessage) {
        val text = noteMessage.body.trim().takeIf { it.isNotBlank() }
        val attachment = noteMessage.attachments.firstOrNull()
        val uri = attachment?.let { decryptForwardUri(it) }
        val pending = com.relay.sms.system.share.IncomingShareHolder.Pending(
            uris = listOfNotNull(uri),
            mimeType = attachment?.mimeType,
            text = text,
            isForward = true,
        )
        if (!pending.isEmpty) incomingShare?.set(pending)
    }

    /** Decrypts one note attachment to a shareable FileProvider URI, or null. */
    private suspend fun decryptForwardUri(attachment: Attachment): Uri? {
        val outcome = resolver.decryptToPlaybackFile(attachment)
        if (outcome !is Outcome.Success) return null
        return runCatching { forwardUriForFile(context, outcome.value) }.getOrNull()
    }

    fun setMapsProvider(provider: MapsProvider) = maps.setMapsProvider(provider)

    fun markMapsProviderAsked() = maps.markMapsProviderAsked()

    /** Round 36 phase 2 — edits a text entry's body (the repository routes client mode). */
    fun editMessage(messageId: Long, newBody: String) {
        if (newBody.isBlank()) return
        viewModelScope.launch { noteRepo.editMessage(messageId, newBody) }
    }

    /** Round 36 phase 2 — client mode: requests one note attachment's bytes, by local id. */
    fun requestNoteDownload(localAttachmentId: Long) {
        viewModelScope.launch {
            runCatching { clientAttachmentDownloader().requestNote(localAttachmentId) }
        }
    }

    /** Round 36 phase 2 — the attachment downloader, via the entry point (see [ThreadViewModel]). */
    private fun clientAttachmentDownloader(): com.relay.sms.sync.client.ClientAttachmentDownloader =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            com.relay.sms.sync.client.ClientAttachmentDownloaderEntryPoint::class.java,
        ).clientAttachmentDownloader()

    fun onAttachmentPicked(uri: Uri, kind: AttachmentKind) = staging.onAttachmentPicked(uri, kind)

    fun showStickerFailed(message: String) = staging.showStickerFailed(message)

    fun removePendingAttachment(path: String) = staging.removePendingAttachment(path)

    fun startRecording() = voice.startRecording()

    fun stopRecording() = voice.stopRecording()

    fun cancelRecording() = voice.cancelRecording()

    fun togglePlayback(attachment: Attachment) = voice.togglePlayback(attachment)

    fun seekPlaybackTo(positionMs: Int) = voice.seekPlaybackTo(positionMs)

    // — Note actions (the panel + the list sheet call these)

    /** Renames the note (blank titles are ignored; the title caps at [NOTE_TITLE_MAX_LENGTH]). */
    fun renameNote(title: String) {
        val clean = title.trim().take(NOTE_TITLE_MAX_LENGTH)
        if (clean.isBlank()) return
        viewModelScope.launch { noteRepo.renameNote(noteId, clean) }
    }

    /** Deletes the note and emits [Event.NoteDeleted] so the screen pops. */
    fun deleteNote() {
        viewModelScope.launch {
            noteRepo.deleteNote(noteId)
            _events.tryEmit(Event.NoteDeleted)
        }
    }

    /** Sets the note's bubble colour (`null` = default brand blue). */
    fun setBubbleColor(colorArgb: Int?) {
        viewModelScope.launch { noteRepo.setBubbleColor(noteId, colorArgb) }
    }

    /** Exports the whole note to PDF (the use case refuses an empty note). */
    fun exportToPdf() {
        if (_state.value.isExporting || !_state.value.canExport) return
        viewModelScope.launch {
            _state.update { it.copy(isExporting = true) }
            when (val res = exportPdf(noteId)) {
                is Outcome.Success -> _events.tryEmit(Event.PdfReady(res.value.shareUri, res.value.pages))
                is Outcome.Failure -> _events.tryEmit(
                    Event.ShowSnackbar(context.getString(R.string.snack_pdf_export_failed), isError = true),
                )
            }
            _state.update { it.copy(isExporting = false) }
        }
    }

    fun registerExternalPlaybackFile(file: File) = voice.registerExternalPlaybackFile(file)

    suspend fun saveAttachmentCopy(attachment: Attachment, targetUri: Uri): Boolean =
        staging.saveAttachmentCopy(attachment, targetUri)

    override fun onCleared() {
        super.onCleared()
        voice.clear()
    }

    companion object {
        /** First tail window (same as the thread). */
        const val INITIAL_WINDOW_SIZE: Int = 50

        /** Rows added per "load older" (same as the thread). */
        const val PAGE_SIZE: Int = 200

        /** Staging cap per file — the thread's copy cap and the backup per-attachment cap. */
        const val STAGING_CAP_BYTES: Long = 25L * 1024 * 1024

        /** Staging subdirectory of `cacheDir` for pre-encryption picks. */
        const val STAGING_DIR: String = "notes_outgoing"
    }
}
