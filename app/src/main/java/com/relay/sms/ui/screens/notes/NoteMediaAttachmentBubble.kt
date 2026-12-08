/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.domain.notes.NoteAttachmentResolver
import com.relay.sms.sync.client.ClientDownloadState
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.MediaAttachmentBubble
import com.relay.sms.ui.components.MediaPreviewOverrides
import com.relay.sms.ui.components.ReplyQuotePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Notes — the media bubble for a note entry: [MediaAttachmentBubble]
 * with the encrypted-preview seam ([MediaPreviewOverrides]).
 *
 * Each attachment resolves to a decrypted Coil model on first render:
 * an image decrypts to memory (plaintext bytes, never written to
 * disk — Coil's `ByteArrayMapper` feeds them to the decoder); a video
 * decrypts to a playback file, its first frame is extracted, and the
 * file is released immediately (the frame bitmap is the model — the
 * playback file has no extension, so Coil's video-frame decoder would
 * not match it). A file attachment needs no model (the icon tile).
 *
 * A decrypt that fails leaves a null model: the bubble renders the
 * neutral placeholder (parity with a missing SMS file) and logs —
 * the ciphertext URI is never handed to Coil. The models live in a
 * state map keyed by attachment id, so a re-render never re-decrypts.
 */
@Composable
fun NoteMediaAttachmentBubble(
    displayMessage: Message,
    noteMessage: NoteMessage,
    resolver: NoteAttachmentResolver,
    onOpenAttachment: (Attachment) -> Unit,
    showTimestamp: Boolean,
    customBubbleColorArgb: Int? = null,
    onDelete: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    /**
     * Round 60 (i) — null when the entry has no text (forward is
     * text-only: the attachment points at an encrypted file).
     */
    onForward: (() -> Unit)? = null,
    /**
     * Round 60 (i) — the bubble menu toggles: the note's pin state
     * + handler, and the smart-action handler. React stays null
     * (notes have no reactions); reply rides [onReply] since
     * round 71 item 18.
     */
    toggles: BubbleMenuToggles? = null,
    /** Round 36 phase 2 — client mode: the note download states, keyed by local attachment id. */
    downloadStates: Map<Long, ClientDownloadState> = emptyMap(),
    /** Round 36 phase 2 — client mode: requests one note attachment's bytes, by local id. */
    onRequestDownload: ((Long) -> Unit)? = null,
    /**
     * Round 71 item 18 — null = no Reply entry. Forwarded to
     * [MediaAttachmentBubble] (which used to hardcode it to null
     * for notes).
     */
    onReply: (() -> Unit)? = null,
    /**
     * Round 71 item 18 — the embedded quote for a replying entry.
     * Null = not a reply. Forwarded to [MediaAttachmentBubble].
     */
    repliedToPreview: ReplyQuotePreview? = null,
    /**
     * Round 72 — tap-to-jump for reply quotes: forwarded to
     * [MediaAttachmentBubble], whose quote is its own tappable
     * region. Null = the quote is not tappable.
     */
    onQuoteClick: (() -> Unit)? = null,
) {
    val attachments = noteMessage.attachments
    val models = remember { mutableStateMapOf<Long, Any?>() }
    LaunchedEffect(noteMessage.id, attachments) {
        for (attachment in attachments) {
            if (models.containsKey(attachment.id)) continue
            val model: Any? = when {
                attachment.isImage || attachment.fileName?.endsWith(".tgs", ignoreCase = true) == true ->
                    when (val res = resolver.decryptToMemory(attachment)) {
                        is Outcome.Success -> res.value
                        is Outcome.Failure -> null
                    }

                attachment.mimeType.startsWith("video/", ignoreCase = true) ->
                    when (val res = resolver.decryptToPlaybackFile(attachment)) {
                        is Outcome.Success -> {
                            // The frame extraction is blocking I/O
                            // (MediaMetadataRetriever) — off the
                            // composition thread.
                            val frame = withContext(Dispatchers.IO) {
                                extractVideoFrame(res.value)
                            }
                            resolver.releasePlaybackFile(res.value)
                            frame
                        }

                        is Outcome.Failure -> null
                    }

                else -> null
            }
            models[attachment.id] = model
        }
    }
    val overrides = remember(onOpenAttachment) {
        MediaPreviewOverrides(
            imageModel = { attachment -> models[attachment.id] },
            onOpen = onOpenAttachment,
        )
    }
    val first = attachments.firstOrNull() ?: return
    MediaAttachmentBubble(
        message = displayMessage,
        attachment = first,
        autres = attachments.drop(1),
        showTimestamp = showTimestamp,
        showStatus = false,
        onDelete = onDelete,
        onReply = onReply,
        repliedToPreview = repliedToPreview,
        onQuoteClick = onQuoteClick,
        onReact = null,
        onCopy = onCopy,
        onForward = onForward,
        toggles = toggles,
        previewOverrides = overrides,
        customBubbleColorArgb = customBubbleColorArgb,
        downloadStates = downloadStates,
        onRequestDownload = onRequestDownload,
    )
}

/**
 * Notes — extracts the first frame of a video file as a bitmap
 * scaled to at most [maxPx] on the long edge (the thread's 480 px
 * thumbnail cap). Fully guarded: an unreadable file yields null,
 * never a crash. Shared by the thread bubble and the panel tile.
 */
internal fun extractVideoFrame(file: File, maxPx: Int = 480): Bitmap? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        val frame = retriever.getFrameAtTime(0) ?: return@runCatching null
        val longest = maxOf(frame.width, frame.height)
        if (longest <= maxPx) {
            frame
        } else {
            val scale = maxPx.toFloat() / longest
            Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        }
    } finally {
        runCatching { retriever.release() }
    }
}.getOrNull()

/**
 * Notes — the collapsed photo stack for a grouped run of note
 * entries (Kristin 2026-12-08: desktop notes group images, mobile
 * notes did not). The thread's [ImageGroupStackBubble] with the
 * decrypted-model seam: every member photo decrypts to memory
 * first, exactly like [NoteMediaAttachmentBubble], so the stack
 * front/peeks never load ciphertext. Tap expands (the screen
 * flips the group open and the entries render normally below);
 * long-press opens the leader entry's menu.
 */
@Suppress("LongParameterList")
@Composable
internal fun NoteImageGroupStackBubble(
    group: com.relay.sms.ui.screens.thread.ImageGroup,
    memberEntries: List<NoteMessage>,
    resolver: NoteAttachmentResolver,
    onOpenAttachment: (Attachment) -> Unit,
    showTimestamp: Boolean,
    customBubbleColorArgb: Int? = null,
    onExpand: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onForward: (() -> Unit)? = null,
    toggles: BubbleMenuToggles? = null,
    onPhoneClick: (String) -> Unit = {},
) {
    val attachments = memberEntries.flatMap { it.attachments }
    val models = remember { mutableStateMapOf<Long, Any?>() }
    LaunchedEffect(group.key, attachments) {
        for (attachment in attachments) {
            if (models.containsKey(attachment.id)) continue
            models[attachment.id] = when (val res = resolver.decryptToMemory(attachment)) {
                is Outcome.Success -> res.value
                is Outcome.Failure -> null
            }
        }
    }
    val overrides = remember(onOpenAttachment) {
        MediaPreviewOverrides(
            imageModel = { attachment -> models[attachment.id] },
            onOpen = onOpenAttachment,
        )
    }
    com.relay.sms.ui.components.ImageGroupStackBubble(
        members = group.members,
        imageCount = group.imageCount,
        customBubbleColorArgb = customBubbleColorArgb,
        showTimestamp = showTimestamp,
        showStatus = false,
        onExpand = onExpand,
        onDelete = onDelete,
        onReply = onReply,
        onForward = onForward,
        toggles = toggles,
        onPhoneClick = onPhoneClick,
        previewOverrides = overrides,
    )
}
