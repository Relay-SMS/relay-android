/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.ui.components.ReplyQuotePreview

/**
 * Round 71 item 18 — the reply quote for a note entry, as a pure
 * function (unit-testable on plain JVM; the thread's `previewFor`
 * is inline in [NoteThreadScreen], this one is shared by the
 * screen's list and its composer chip).
 *
 * Every note entry is the user's own, so the quote's sender is
 * ALWAYS [youLabel] ("You") — there is no peer to name. The
 * target resolves by local id in the same note's loaded list
 * ([messagesById]); a target that is missing (deleted, or
 * outside the loaded window) renders the deleted fallback —
 * the thread's `previewFor` pattern, with the same "—" sender
 * and [deletedLabel] body. Null when the entry is not a reply.
 *
 * The body is capped at 140 characters, like the thread's
 * `previewOf`; the composable truncates it visually with an
 * ellipsis as well. An attachment-only target has an empty body,
 * so its quote shows the name with an empty second line — the
 * same as an SMS media reply today.
 */
internal fun noteReplyPreviewFor(
    message: NoteMessage,
    messagesById: Map<Long, NoteMessage>,
    youLabel: String,
    deletedLabel: String,
): ReplyQuotePreview? {
    val targetId = message.replyToMessageId ?: return null
    val target = messagesById[targetId]
        ?: return ReplyQuotePreview(senderLabel = "—", body = deletedLabel, isFromSelf = false)
    return ReplyQuotePreview(
        senderLabel = youLabel,
        body = target.body.take(140),
        isFromSelf = true,
    )
}
