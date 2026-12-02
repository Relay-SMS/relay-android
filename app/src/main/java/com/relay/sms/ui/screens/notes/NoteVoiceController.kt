/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import android.content.Context
import android.net.Uri
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.data.voice.VoiceRecorder
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.notes.NoteAttachmentResolver
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

/**
 * Voice recording + audio playback for one note thread, extracted
 * from [NoteThreadViewModel] so the ViewModel stays under Detekt's
 * LargeClass (600 LOC) threshold. The recorder is NOT coupled to
 * MMS sending: a finished clip stages as a pending audio chip and
 * saves with the entry; there is no pre-save playback review in v1.
 *
 * State lives here (the playback state, the active playback file,
 * the recording job); the ViewModel's [NoteThreadViewModel.UiState]
 * voice state and pending attachments are updated through the
 * callbacks, and one-shot events flow through [emitEvent] — the
 * controller never touches the ViewModel's state flow directly.
 */
class NoteVoiceController(
    private val scope: CoroutineScope,
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val voiceRecorder: VoiceRecorder,
    private val playbackController: VoicePlaybackController,
    private val resolver: NoteAttachmentResolver,
    private val voiceState: () -> NoteThreadViewModel.VoiceState,
    private val onVoiceState: (NoteThreadViewModel.VoiceState) -> Unit,
    private val onVoiceClipStaged: (NoteThreadViewModel.PendingNoteAttachment) -> Unit,
    private val emitEvent: (NoteThreadViewModel.Event) -> Unit,
) {
    /** The playback controller's state (the audio bubbles read it via a lambda). */
    val playbackState: StateFlow<VoicePlaybackController.PlaybackState> = playbackController.state

    /** The in-app audio playback file, released when another clip starts or on clear. */
    private var activePlaybackFile: File? = null

    /**
     * Playback files handed to EXTERNAL viewers (the opener registers
     * them here): released in [clear] — there is no way to know
     * when an external viewer finishes, so the resolver's 24 h stale
     * purge is the backstop for a file that outlives the screen.
     */
    private val externalPlaybackFiles = mutableListOf<File>()

    private var recordingJob: Job? = null

    /**
     * Starts a recording (the screen checks RECORD_AUDIO first).
     * Round 71 — the caps are a switch now: by default a recording
     * runs until stopped (120 s / 280 KB only when "Limit voice
     * message length" is ON in Settings → Sending).
     */
    fun startRecording() {
        if (voiceState() is NoteThreadViewModel.VoiceState.Recording) return
        scope.launch { runCatching { voiceRecorder.pruneOld() } }
        recordingJob = scope.launch {
            voiceRecorder.record().collect { event ->
                when (event) {
                    is VoiceRecorder.Event.Tick ->
                        onVoiceState(NoteThreadViewModel.VoiceState.Recording(event.elapsedMs))

                    is VoiceRecorder.Event.Completed -> {
                        onVoiceState(NoteThreadViewModel.VoiceState.Idle)
                        stageVoiceClip(event.result)
                    }

                    is VoiceRecorder.Event.Failed -> {
                        onVoiceState(NoteThreadViewModel.VoiceState.Idle)
                        emitEvent(
                            NoteThreadViewModel.Event.ShowSnackbar(
                                context.getString(R.string.note_attachment_failed),
                                isError = true,
                            ),
                        )
                    }
                }
            }
        }
    }

    /** Stops the recording: the [VoiceRecorder.Event.Completed] flows through the collector. */
    fun stopRecording() {
        voiceRecorder.stop()
    }

    /** Cancels the recording: the recorder deletes its file and the flow closes silently. */
    fun cancelRecording() {
        voiceRecorder.cancel()
        recordingJob?.cancel()
        recordingJob = null
        onVoiceState(NoteThreadViewModel.VoiceState.Idle)
    }

    /**
     * Stages a finished voice clip: the recorder's file
     * copies into `notes_outgoing` and the original is deleted, so no
     * plaintext clip lingers in the recorder's directory. Notes save
     * locally, so no MMS cap applies here — the recorder's length
     * switch still caps the recording itself when it is ON.
     */
    private fun stageVoiceClip(result: VoiceRecorder.Result) {
        scope.launch(io) {
            val dir = File(context.cacheDir, NoteThreadViewModel.STAGING_DIR).apply { mkdirs() }
            val target = File(dir, "voice-${System.currentTimeMillis()}.3gp")
            val copied = runCatching {
                result.file.copyTo(target, overwrite = true)
                runCatching { result.file.delete() }
                true
            }.getOrDefault(false)
            if (!copied) {
                emitEvent(
                    NoteThreadViewModel.Event.ShowSnackbar(
                        context.getString(R.string.note_attachment_failed),
                        isError = true,
                    ),
                )
                return@launch
            }
            onVoiceClipStaged(
                NoteThreadViewModel.PendingNoteAttachment(
                    path = target.absolutePath,
                    mimeType = result.mimeType,
                    fileName = context.getString(R.string.thread_pinned_voice),
                    sizeBytes = target.length(),
                    durationMs = result.durationMs,
                ),
            )
        }
    }

    // — Audio playback (the controller is shared with the thread; the
    // key is the attachment's `localUri`, matching the bubble's
    // `derivedStateOf` key — the URI is an identity here, never a
    // source: the player gets the decrypted playback file's URI.)

    /**
     * Toggles playback of an audio attachment. Same clip: the
     * controller pauses/resumes without touching the file. Another
     * clip: decrypt to a playback file, release the previous clip's
     * file, and hand the new file to the controller.
     */
    fun togglePlayback(attachment: Attachment) {
        val key = attachment.localUri
        if (playbackController.state.value.activeKey == key) {
            playbackController.toggle(key, Uri.EMPTY)
            return
        }
        scope.launch {
            when (val res = resolver.decryptToPlaybackFile(attachment)) {
                is Outcome.Success -> {
                    activePlaybackFile?.let { resolver.releasePlaybackFile(it) }
                    activePlaybackFile = res.value
                    playbackController.toggle(key, Uri.fromFile(res.value))
                }

                is Outcome.Failure -> {
                    Timber.w("NoteThreadViewModel: decrypt for playback failed")
                    emitEvent(
                        NoteThreadViewModel.Event.ShowSnackbar(
                            context.getString(R.string.note_open_failed),
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /** Seeks within whichever clip is currently active in the playback controller. */
    fun seekPlaybackTo(positionMs: Int) {
        playbackController.seekTo(positionMs)
    }

    /**
     * Registers a playback file handed to an external viewer (the
     * note opener calls this): it is released in [clear] — there
     * is no way to know when an external viewer finishes.
     */
    fun registerExternalPlaybackFile(file: File) {
        externalPlaybackFiles.add(file)
    }

    /** Releases everything voice owns: called from the ViewModel's `onCleared`. */
    fun clear() {
        recordingJob?.cancel()
        voiceRecorder.cancel()
        playbackController.stop()
        activePlaybackFile?.let { resolver.releasePlaybackFile(it) }
        activePlaybackFile = null
        externalPlaybackFiles.forEach { resolver.releasePlaybackFile(it) }
        externalPlaybackFiles.clear()
    }
}
