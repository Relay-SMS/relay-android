/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.categories.MessageCategory

/**
 * Phase 2 (notes sync) — the parsed wire data the client mirror
 * hands to [NoteRepository]: ids as Longs, never decimal strings,
 * so the repository never has to guess (the `SyncedConversationData`
 * pattern — see `WireMappers`). A row whose wire id does not parse
 * is dropped by the mapper before it gets here.
 *
 * The wire's `message_count` is NOT carried: the mobile list shows
 * the preview, never a count — the desktop uses it, the mirror does
 * not need it.
 */

/** One synced note, parsed from the wire. */
data class SyncedNoteData(
    val hubNoteId: Long,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastMessageAt: Long?,
    val lastMessagePreview: String?,
    val pinned: Boolean,
    val archived: Boolean,
    /**
     * Round 63 — the hub id of the note's pinned entry + the pin
     * date, mirroring `SyncedConversationData`'s pinned-message
     * fields. Null = nothing pinned (or a frame from an older hub
     * that carries no pin — the fields default so it still parses).
     * The mirror resolves the hub id to a local id on upsert; an
     * entry that has not arrived yet waits in the repository's
     * pending map until its message lands.
     */
    val pinnedMessageHubId: Long? = null,
    val pinnedMessageAt: Long? = null,
    /** The note lives in the Vault (hidden from the main list). */
    val inVault: Boolean = false,
    /** The built-in category, or null (Personal default / custom). */
    val category: MessageCategory? = null,
    /** The custom category id (hub ids land verbatim on a tablet). */
    val customCategoryId: Long? = null,
)

/** One synced note entry, parsed from the wire. */
data class SyncedNoteMessageData(
    val hubMessageId: Long,
    val hubNoteId: Long,
    val body: String,
    val date: Long,
    val edited: Boolean,
    val clientMessageId: String?,
    val attachments: List<SyncedNoteAttachmentData>,
    /**
     * Round 71 item 18 — the entry this one replies to, as the
     * HUB's Room id (the wire's `reply_to_message_id`). Null =
     * not a reply. The mirror resolves it to a local id on
     * upsert (a target that has not landed yet waits in the
     * repository's pending map until its message arrives).
     */
    val replyToHubMessageId: Long? = null,
)

/** One synced note attachment's metadata, parsed from the wire — no bytes. */
data class SyncedNoteAttachmentData(
    val hubAttachmentId: Long,
    val mimeType: String,
    val fileName: String?,
    val sizeBytes: Long,
    val width: Int?,
    val height: Int?,
    val durationMs: Long?,
)

/** What a synced-note upsert did: the local row + whether it was created. */
data class SyncedNoteResult(
    val localId: Long,
    val created: Boolean,
)

/** What a synced-message upsert did: the local row + whether it was inserted. */
data class SyncedNoteMessageResult(
    val localId: Long,
    val inserted: Boolean,
)
