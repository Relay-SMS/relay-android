/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.model

/**
 * One entry in a [Note]: the user's own text and/or attachments. There is no delivery
 * lifecycle (a local save has no status), no direction (every entry is the user's own) and
 * no read/starred/reaction state in v1.
 *
 * [attachments] reuse the domain [Attachment] model. For note attachments,
 * `Attachment.messageId` is the NOTE message id, and `Attachment.localUri` points at the
 * ENCRYPTED file on disk — decrypt through `NoteAttachmentResolver`, never by reading the
 * URI directly (Coil would render ciphertext).
 */
data class NoteMessage(
    val id: Long,
    /** UUID v4, assigned at creation; the backup dedup key. */
    val uuid: String,
    val noteId: Long,
    /** Entry text; may be empty when the entry is attachment-only. */
    val body: String,
    /** Epoch ms the entry was saved (or imported). */
    val date: Long,
    val attachments: List<Attachment> = emptyList(),
    /**
     * Phase 2 — true once the entry's text was edited (hub or
     * client). The thread renders an "Edited" marker under the
     * bubble; the flag crosses the wire on `SyncedNoteMessage`.
     */
    val edited: Boolean = false,
    /**
     * Round 71 item 18 — the entry this one replies to, as the
     * LOCAL id of the target entry in the same note (the SMS
     * `Message.replyToMessageId` pattern). Null = not a reply.
     * Every entry is the user's own, so a reply here is always
     * a reply to your own entry — the quote names its sender
     * "You". The id is local: the sync wire carries the target's
     * HUB id instead (`SyncedNoteMessageData.replyToHubMessageId`),
     * and the mirror resolves it back to a local id on upsert.
     */
    val replyToMessageId: Long? = null,
)
