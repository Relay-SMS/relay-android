/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.model

data class Message(
    val id: Long,
    val conversationId: Long,
    val address: String,
    val body: String,
    val type: Type,
    val direction: Direction,
    val date: Long,
    val dateSent: Long?,
    val read: Boolean,
    val starred: Boolean,
    val status: Status,
    val errorCode: Int?,
    val attachmentsCount: Int,
    val subId: Int?,
    val scheduledAt: Long?,
    val attachments: List<Attachment> = emptyList(),
    /**
     * Local id of the message this one is replying to (#8 contextual reply). NULL for regular
     * messages. The UI resolves the preview by looking up [id] in the same conversation's
     * loaded list — a dangling reference (quoted message deleted) renders a fallback placeholder.
     */
    val replyToMessageId: Long? = null,
    /**
     * Item 7 — the quote snapshot: the quoted message's sender
     * address ([replyQuoteSender]) and its first ~140 characters
     * ([replyQuoteText]), as carried on the wire. The UI renders
     * the quote from [replyToMessageId] when it resolves, and
     * falls back to this snapshot when the target is missing (or
     * was deleted after resolving). Null on rows that are not
     * replies. Synced to linked devices like [replyToMessageId].
     */
    val replyQuoteSender: String? = null,
    val replyQuoteText: String? = null,
    /**
     * v1.3.0 — réaction emoji locale posée par l'utilisateur. `null` = pas de réaction.
     * Une seule réaction par message (la mienne), pas standardisée en SMS donc pas envoyée
     * — purement local pour annoter son propre fil.
     */
    val reactionEmoji: String? = null,
    /**
     * Round 54 — who set [reactionEmoji]: the reactor's raw address
     * for a peer's tapback, `null` for our own reaction and for rows
     * stored before the author columns existed (unknown owner). The
     * UI resolves the display name from it, like any sender address.
     */
    val reactionByAddress: String? = null,
    /**
     * Round 54 — `true` only when the reaction is ours (set on this
     * phone or from a linked device). `false` for a peer's reaction
     * AND for unknown-ownership rows — the picker toggle only
     * removes when this is `true`, so an unknown badge can be
     * replaced but never removed by tapping it.
     */
    val reactionIsOwn: Boolean = false,
    /**
     * Slice 3 — clé d'idempotence d'un envoi fait depuis un appareil lié (UUID généré par
     * l'appareil pour cet envoi). `null` pour tout le reste. Une seule ligne par envoi la
     * porte — celle que l'appareil affiche.
     */
    val clientMessageId: String? = null,
    /**
     * E2E (schema v22) — this message was encrypted on the wire
     * (Relay-to-Relay text, media, or group message). The UI shows
     * a lock on its timestamp line; plain messages (a plain MMS,
     * the first plain message to a new contact) carry no lock.
     * Round 49 — the lock covers encrypted media, voice, and
     * video too, not just text. Round 47 —
     * the outgoing bubble colour keys on this flag too (blue when
     * encrypted, green `#3BA803` when plain). Note display
     * projections set it as well: a note entry is encrypted at
     * rest, so it keeps the blue default (see [NoteMessage.toDisplayMessage]).
     */
    val encrypted: Boolean = false,
    /**
     * E2E (schema v22) — placeholder: the ciphertext arrived but
     * could not be decrypted (no session, reinstalled peer). The
     * UI renders the "couldn't be decrypted" notice-style row
     * instead of a bubble. The raw ciphertext stays on the entity
     * ([com.relay.sms.data.local.db.entity.MessageEntity.ciphertext])
     * for a later retry — it never reaches this model, the UI, or
     * the sync layer.
     */
    val decryptFailed: Boolean = false,
    /**
     * Round 68 — read receipts (Relay-to-Relay, 1:1): when the
     * peer first read this outgoing message, epoch millis (the
     * receipt's "read up to" timestamp). `null` = never read.
     * Only outgoing messages carry it; the UI renders
     * "Read 2:34 PM" on the timestamp line when it is set.
     * Never synced to linked devices (phone-only in round 68).
     */
    val readAt: Long? = null,
) {
    enum class Type { SMS, MMS }
    enum class Direction { INCOMING, OUTGOING }
    enum class Status { PENDING, SENT, DELIVERED, FAILED, RECEIVED, SCHEDULED }

    val isIncoming: Boolean get() = direction == Direction.INCOMING
    val isOutgoing: Boolean get() = direction == Direction.OUTGOING

    /** First audio attachment, if the message carries one. Convenience for the UI dispatch. */
    val audioAttachment: Attachment? get() = attachments.firstOrNull { it.isAudio }
}
