/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.NoteMessage

/**
 * Feedback round 5 — pinned-message banner helpers (pure, unit-tested in
 * [PinnedMessagePreviewTest]).
 *
 * The banner shows the sender ("You" for your own messages, the contact or
 * group-member name otherwise), the message text truncated to one line, and a
 * "Pinned · date at time" line with the PIN date. A pinned media/voice
 * message has no text to show, so the banner falls back to a short preview
 * label (Photo / Video / Voice message / file name).
 */

/**
 * One-line preview for the pinned banner. The body wins when it is
 * non-blank (a captioned photo shows its caption, not "Photo"); otherwise
 * the first attachment decides: image → [photoLabel], video → [videoLabel],
 * audio → [voiceLabel], anything else → its file name, or [fileLabel] when
 * the attachment has no name either.
 */
fun pinnedPreviewText(
    message: Message,
    photoLabel: String,
    videoLabel: String,
    voiceLabel: String,
    fileLabel: String,
): String {
    if (message.body.isNotBlank()) return hideSignalPackLink(message.body)
    val attachment = message.attachments.firstOrNull() ?: return fileLabel
    return pinnedAttachmentPreviewText(
        attachment,
        photoLabel,
        videoLabel,
        voiceLabel,
        fileLabel,
    )
}

/**
 * Round 63 — the same preview for a note entry: the body wins when
 * non-blank, otherwise the first attachment decides (same labels as
 * the thread's banner — a note entry reuses the domain [Attachment]
 * model, so the fallback reads identically).
 */
fun pinnedPreviewText(
    message: NoteMessage,
    photoLabel: String,
    videoLabel: String,
    voiceLabel: String,
    fileLabel: String,
): String {
    if (message.body.isNotBlank()) return hideSignalPackLink(message.body)
    val attachment = message.attachments.firstOrNull() ?: return fileLabel
    return pinnedAttachmentPreviewText(
        attachment,
        photoLabel,
        videoLabel,
        voiceLabel,
        fileLabel,
    )
}

/**
 * Sender line for the pinned banner. Your own messages read [youLabel];
 * a 1-to-1 incoming message reads the conversation [title]; a group
 * incoming message reads the sender's resolved name when known
 * ([memberNames]), falling back to the raw address.
 */
fun pinnedSenderLabel(
    message: Message,
    isGroup: Boolean,
    title: String,
    memberNames: Map<String, String>,
    youLabel: String,
): String = when {
    message.isOutgoing -> youLabel
    isGroup -> memberNames[message.address] ?: message.address
    else -> title
}

private fun pinnedAttachmentPreviewText(
    attachment: Attachment,
    photoLabel: String,
    videoLabel: String,
    voiceLabel: String,
    fileLabel: String,
): String {
    // An HD chunk part is octet-stream under a wire name: the
    // name carries the kind, so it previews as Video/Photo,
    // never as the chunk file name or a generic attachment.
    parseMediaChunk(attachment.fileName)?.let { chunk ->
        return if (chunk.isVideo) videoLabel else photoLabel
    }
    return when {
        attachment.isAudio -> voiceLabel
        attachment.isImage -> photoLabel
        attachment.mimeType.startsWith("video/", ignoreCase = true) -> videoLabel
        else -> attachment.fileName?.takeIf { it.isNotBlank() } ?: fileLabel
    }
}
