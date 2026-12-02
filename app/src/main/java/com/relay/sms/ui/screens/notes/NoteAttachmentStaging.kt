/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.relay.sms.R
import com.relay.sms.core.io.LectureBornee
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.notes.NoteAttachmentResolver
import com.relay.sms.ui.components.AttachmentKind
import com.relay.sms.ui.screens.thread.ContactCardSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Attachment staging for one note thread, extracted from
 * [NoteThreadViewModel] so the ViewModel stays under Detekt's
 * LargeClass (600 LOC) threshold: staging a picked attachment,
 * removing a staged one, saving a decrypted copy, and the staging
 * copy guards (mirroring ThreadViewModel's).
 *
 * The staged list itself stays in the ViewModel's
 * [NoteThreadViewModel.UiState] and is updated through the
 * callbacks ([onStaged], [onRemoved]); one-shot events flow
 * through [emitEvent]. [hasNote] guards staging before the note
 * hydrates.
 */
class NoteAttachmentStaging(
    private val scope: CoroutineScope,
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val resolver: NoteAttachmentResolver,
    private val hasNote: () -> Boolean,
    private val onStaged: (NoteThreadViewModel.PendingNoteAttachment) -> Unit,
    private val onRemoved: (String) -> Unit,
    private val emitEvent: (NoteThreadViewModel.Event) -> Unit,
) {
    /**
     * Stages a picked attachment: a contact resolves to its vCard
     * (see [ContactCardSource]); anything else copies to
     * `cacheDir/notes_outgoing`, bounded at
     * [NoteThreadViewModel.STAGING_CAP_BYTES] with the same two
     * guards as the thread (declared size, then [LectureBornee]).
     * The copy is the ORIGINAL — no compression, no MMS budget.
     */
    fun onAttachmentPicked(uri: Uri, kind: AttachmentKind) {
        if (!hasNote()) return
        scope.launch {
            val cr = context.contentResolver
            val carte = if (kind == AttachmentKind.CONTACT) {
                val resolue = withContext(io) { ContactCardSource(cr).resoudre(uri) }
                if (resolue == null) {
                    emitEvent(
                        NoteThreadViewModel.Event.ShowSnackbar(
                            context.getString(R.string.note_attachment_failed),
                            isError = true,
                        ),
                    )
                    return@launch
                }
                resolue
            } else {
                null
            }
            val source = carte?.uri ?: uri
            val displayName = carte?.nomDeFichier
                ?: resolveDisplayName(io, context.contentResolver, uri)
                ?: context.getString(R.string.attachment_generic_name)
            // A .tgs sticker has no resolver MIME type; the photo
            // fallback would mislabel it image/jpeg.
            val mime = carte?.mime
                ?: com.relay.sms.data.stickers.stickerMimeTypeForFileName(displayName)
                ?: cr.getType(uri) ?: when (kind) {
                AttachmentKind.PHOTO -> "image/jpeg"
                AttachmentKind.VIDEO -> "video/mp4"
                else -> "application/octet-stream"
            }
            val file = copyToStaging(source, mime)
            if (file == null) {
                emitEvent(
                    NoteThreadViewModel.Event.ShowSnackbar(
                        context.getString(R.string.note_attachment_failed),
                        isError = true,
                    ),
                )
                return@launch
            }
            onStaged(
                NoteThreadViewModel.PendingNoteAttachment(
                    path = file.absolutePath,
                    mimeType = mime,
                    fileName = displayName,
                    sizeBytes = file.length(),
                ),
            )
        }
    }

    /**
     * Round A — a custom-pack sticker failed to resolve for sending/saving.
     * The message arrives already resolved (the screen hoists it with
     * `stringResource`): a `context.getString` here fails the build
     * (LocalContextGetResourceValueCall) because this is reached from a
     * directly-passed picker lambda.
     */
    fun showStickerFailed(message: String) {
        emitEvent(
            NoteThreadViewModel.Event.ShowSnackbar(
                message,
                isError = true,
            ),
        )
    }

    /** Removes a staged attachment and deletes its staging file. */
    fun removePendingAttachment(path: String) {
        onRemoved(path)
        scope.launch(io) { runCatching { File(path).delete() } }
    }

    /**
     * Saves a decrypted copy of an attachment to a user-picked SAF
     * location (the details panel's save-a-copy). The resolver
     * flushes but does not close the stream; the `use` closes it.
     */
    suspend fun saveAttachmentCopy(attachment: Attachment, targetUri: Uri): Boolean =
        withContext(io) {
            runCatching {
                context.contentResolver.openOutputStream(targetUri)?.use { out ->
                    resolver.decryptToStream(attachment, out) is Outcome.Success
                } ?: false
            }.getOrDefault(false)
        }

    // — Staging helpers (mirroring ThreadViewModel's copy guards)

    private suspend fun copyToStaging(uri: Uri, mime: String): File? = withContext(io) {
        val ext = mime.substringAfter('/', "bin").take(8).replace(Regex("[^A-Za-z0-9]"), "")
        val dir = File(context.cacheDir, NoteThreadViewModel.STAGING_DIR).apply { mkdirs() }
        val target = File(
            dir,
            "${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().take(8)}.${ext.ifBlank { "bin" }}",
        )
        val declaredSize = declaredSizeOf(io, context.contentResolver, uri)
        if (declaredSize != null && declaredSize > NoteThreadViewModel.STAGING_CAP_BYTES) return@withContext null
        runCatching {
            val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
            val kept = LectureBornee.recopier(input, target, NoteThreadViewModel.STAGING_CAP_BYTES)
            if (kept) target else null
        }.getOrNull()
    }
}

/**
 * File-private top-level (not a ViewModel member): pure
 * ContentResolver probes, and the class sits at Detekt's function
 * cap. The dispatcher and resolver are passed in so the callers
 * keep their injected `io` — the helpers themselves hold no state.
 */
private suspend fun declaredSizeOf(
    io: CoroutineDispatcher,
    resolver: ContentResolver,
    uri: Uri,
): Long? = withContext(io) {
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }.getOrNull()
}

private suspend fun resolveDisplayName(
    io: CoroutineDispatcher,
    resolver: ContentResolver,
    uri: Uri,
): String? = withContext(io) {
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()
}
