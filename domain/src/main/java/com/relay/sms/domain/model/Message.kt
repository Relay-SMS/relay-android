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
    /**
     * The `content://mms` row id of an outgoing MMS dispatch, when one was
     * written. Its presence is what tells a real group-MMS row (one dispatch
     * to every member, retryable as a group) from a group echo copy (never
     * dispatched, no system row): both carry the `a;b` member list as their
     * address. `null` for SMS, echoes, and MMS rows whose dispatch never
     * reached the system writeback.
     */
    val mmsSystemId: Long? = null,
    /**
     * Edit/delete (capability flags bit 4) — the stable UUID this
     * encrypted text was identified by on the wire, so a later
     * edit/delete mutation can name it. Null for plain messages,
     * media, reactions, and encrypted texts sent to a peer that
     * never declared edit/delete capability (those went out as
     * legacy payloads with no id, and cannot be edited or deleted
     * for everyone). Stored only on the visible row (the group
     * echo, never the per-member tracking sentinels).
     */
    val e2eMessageId: String? = null,
    /** Edit/delete — when the current body was last edited, epoch millis; null if never. */
    val editedAt: Long? = null,
    /** Edit/delete — the per-message revision: 0 for the original, +1 per applied edit. */
    val editRevision: Int = 0,
    /**
     * Disappearing messages (schema v55) — the timer this message
     * snapshot when it was stored, in milliseconds, or `null`
     * when no timer covered it (timer off, or the message predates
     * the last timer change). A later timer change never rewrites
     * it. See [DisappearingTimer].
     */
    val disappearingTimerMs: Long? = null,
    /**
     * Disappearing messages (schema v55) — epoch ms this message
     * is deleted at, or `null` when it never expires. Outgoing:
     * [date] + [disappearingTimerMs]. Incoming: `null` until first
     * read, then read moment + [disappearingTimerMs] (an incoming
     * message stored already-read expires at [date] + timer).
     * Starred and Vault messages expire too — no exemption.
     */
    val expiresAt: Long? = null,
    /**
     * Direct bolt — true only when this outgoing message was
     * actually delivered over Relay direct (peer acked the
     * text/media insert). SMS/MMS fallback, sending and failed
     * rows stay false; the UI shows Kristin's bolt before
     * Delivered/Read only when this is true.
     */
    val viaDirect: Boolean = false,
) {
    enum class Type { SMS, MMS }
    enum class Direction { INCOMING, OUTGOING }
    enum class Status { PENDING, SENT, DELIVERED, FAILED, RECEIVED, SCHEDULED }

    val isIncoming: Boolean get() = direction == Direction.INCOMING
    val isOutgoing: Boolean get() = direction == Direction.OUTGOING

    /** First audio attachment, if the message carries one. Convenience for the UI dispatch. */
    val audioAttachment: Attachment? get() = attachments.firstOrNull { it.isAudio }
}
