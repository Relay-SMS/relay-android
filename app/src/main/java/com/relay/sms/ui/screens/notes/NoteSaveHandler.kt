/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.relay.sms.R
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.ClientSendGateway
import com.relay.sms.domain.clientmode.NoteSaveAttachment
import com.relay.sms.domain.repository.NoteRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The save path for one note thread, extracted from
 * [NoteThreadViewModel] so the ViewModel stays under Detekt's
 * LargeClass (600 LOC) threshold: the hub-mode save ([save]) and
 * the client-mode save via the hub ([saveViaHub]).
 *
 * The draft + staged files live in the ViewModel's
 * [NoteThreadViewModel.UiState] and are read/written through
 * [state]; [draftRevision] is the ViewModel's revision counter
 * (bumped on every draft keystroke — the save clears the draft
 * only if it is unchanged after the insert, so typing during the
 * save keeps the new text). One-shot events flow through
 * [emitEvent].
 */
class NoteSaveHandler(
    private val scope: CoroutineScope,
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val noteId: Long,
    private val noteRepo: NoteRepository,
    private val sendGateway: ClientSendGateway,
    private val reply: NoteReplyController,
    private val state: MutableStateFlow<NoteThreadViewModel.UiState>,
    private val draftRevision: () -> Int,
    private val emitEvent: (NoteThreadViewModel.Event) -> Unit,
) {
    /**
     * Saves the entry: the text (when non-blank) and/or the staged
     * attachments, as ONE message. The message insert comes first so
     * an attachment failure still leaves the entry saved (with a
     * snackbar); the staging files are deleted either way.
     *
     * No MMS budget, no image compression: notes store originals.
     * Image dimensions are probed (bounds-only) for the sticker
     * filter and the panel; video duration is probed best-effort.
     *
     * Round 36 phase 2 — client mode sends via the hub instead
     * ([saveViaHub]): the save is awaited, and the draft + staged
     * files stay until it answers.
     */
    fun save() {
        val current = state.value
        if (current.isSaving) return
        val body = current.draft
        val staged = current.pendingAttachments
        if (body.isBlank() && staged.isEmpty()) return
        if (current.isClientMode) {
            saveViaHub(body, staged)
            return
        }
        val revision = draftRevision()
        scope.launch {
            state.update { it.copy(isSaving = true) }
            val inserted = runCatching {
                noteRepo.insertMessage(noteId, body, replyToMessageId = reply.target?.id)
            }.getOrNull()
            if (inserted == null) {
                state.update { it.copy(isSaving = false) }
                emitEvent(
                    NoteThreadViewModel.Event.ShowSnackbar(
                        context.getString(R.string.note_save_failed),
                        isError = true,
                    ),
                )
                return@launch
            }
            var failed = 0
            for (item in staged) {
                val file = File(item.path)
                val bytes = withContext(io) { runCatching { file.readBytes() }.getOrNull() }
                if (bytes == null) {
                    failed++
                    continue
                }
                val dims = if (item.mimeType.startsWith("image/", ignoreCase = true)) {
                    probeImageDimensions(bytes)
                } else {
                    null
                }
                val duration = item.durationMs
                    ?: if (item.mimeType.startsWith("video/", ignoreCase = true)) {
                        probeVideoDuration(file)
                    } else {
                        null
                    }
                when (
                    noteRepo.addAttachment(
                        messageId = inserted.id,
                        mimeType = item.mimeType,
                        fileName = item.fileName,
                        plaintext = bytes,
                        width = dims?.first,
                        height = dims?.second,
                        durationMs = duration,
                    )
                ) {
                    is Outcome.Success -> Unit
                    is Outcome.Failure -> failed++
                }
            }
            withContext(io) {
                staged.forEach { runCatching { File(it.path).delete() } }
            }
            val draftIntact = draftRevision() == revision
            state.update {
                it.copy(
                    isSaving = false,
                    pendingAttachments = emptyList(),
                    draft = if (draftIntact) "" else it.draft,
                )
            }
            // Round 71 item 18 — the reply landed: drop the
            // armed target (a failed save above keeps it, so the
            // user can retry with the quote).
            reply.cancelReply()
            if (draftIntact) noteRepo.setDraft(noteId, null)
            if (failed > 0) {
                emitEvent(
                    NoteThreadViewModel.Event.ShowSnackbar(
                        context.getString(R.string.note_attachment_failed),
                        isError = true,
                    ),
                )
            }
        }
    }

    /**
     * Round 36 phase 2 — the client-mode save: the gateway inserts
     * the optimistic row + encrypted attachment copies, uploads
     * each file, sends `save_note_message`, and awaits the ack.
     * Success clears the draft + staged files (as in hub mode);
     * failure KEEPS them — the gateway already deleted the
     * optimistic row + files, so the user retries from the draft
     * and the staged files. A staged file that vanished before the
     * send fails the save before anything is sent.
     */
    private fun saveViaHub(body: String, staged: List<NoteThreadViewModel.PendingNoteAttachment>) {
        val revision = draftRevision()
        scope.launch {
            state.update { it.copy(isSaving = true) }
            val attachments = staged.mapNotNull { item ->
                val file = File(item.path)
                if (!file.exists()) return@mapNotNull null
                val bytes = withContext(io) { runCatching { file.readBytes() }.getOrNull() }
                val dims = if (bytes != null && item.mimeType.startsWith("image/", ignoreCase = true)) {
                    probeImageDimensions(bytes)
                } else {
                    null
                }
                val duration = item.durationMs
                    ?: if (item.mimeType.startsWith("video/", ignoreCase = true)) {
                        probeVideoDuration(file)
                    } else {
                        null
                    }
                NoteSaveAttachment(
                    file = file,
                    mimeType = item.mimeType,
                    fileName = item.fileName,
                    width = dims?.first,
                    height = dims?.second,
                    durationMs = duration,
                )
            }
            if (attachments.size != staged.size) {
                state.update { it.copy(isSaving = false) }
                emitEvent(
                    NoteThreadViewModel.Event.ShowSnackbar(
                        context.getString(R.string.note_attachment_failed),
                        isError = true,
                    ),
                )
                return@launch
            }
            when (
                val result = sendGateway.saveNoteMessage(
                    noteId,
                    body,
                    attachments,
                    // Round 71 item 18 — the armed reply rides
                    // the frame as its local target id; the
                    // gateway resolves it to the hub id.
                    replyToLocalMessageId = reply.target?.id,
                )
            ) {
                is Outcome.Success -> {
                    withContext(io) {
                        staged.forEach { runCatching { File(it.path).delete() } }
                    }
                    val draftIntact = draftRevision() == revision
                    state.update {
                        it.copy(
                            isSaving = false,
                            pendingAttachments = emptyList(),
                            draft = if (draftIntact) "" else it.draft,
                        )
                    }
                    // Round 71 item 18 — the reply landed: drop
                    // the armed target (a failed save below keeps
                    // it for a retry).
                    reply.cancelReply()
                    if (draftIntact) noteRepo.setDraft(noteId, null)
                }

                is Outcome.Failure -> {
                    state.update { it.copy(isSaving = false) }
                    val message = when (result.error) {
                        is AppError.ClientOffline ->
                            context.getString(R.string.error_send_client_offline)

                        else -> context.getString(R.string.note_save_failed)
                    }
                    emitEvent(NoteThreadViewModel.Event.ShowSnackbar(message, isError = true))
                }
            }
        }
    }
}

/**
 * Bounds-only image dimension probe. Fully guarded: `BitmapFactory`
 * throws on plain JVM (unit tests), and a corrupt header yields
 * non-positive dimensions — both read as "unknown", never a crash.
 *
 * File-private top-level (not a ViewModel member): pure helpers, and
 * the class sits at Detekt's function cap.
 */
private fun probeImageDimensions(bytes: ByteArray): Pair<Int, Int>? = runCatching {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val w = options.outWidth
    val h = options.outHeight
    if (w > 0 && h > 0) w to h else null
}.getOrNull()

/** Best-effort video duration probe (null when the file is unreadable). */
private fun probeVideoDuration(file: File): Long? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
    } finally {
        runCatching { retriever.release() }
    }
}.getOrNull()
