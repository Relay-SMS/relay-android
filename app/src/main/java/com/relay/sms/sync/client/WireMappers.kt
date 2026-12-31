/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.repository.SyncedAttachmentData
import com.relay.sms.data.repository.SyncedConversationData
import com.relay.sms.data.repository.SyncedMessageData
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.repository.SyncedNoteAttachmentData
import com.relay.sms.domain.repository.SyncedNoteData
import com.relay.sms.domain.repository.SyncedNoteMessageData
import com.relay.sms.sync.SyncedAttachment
import com.relay.sms.sync.SyncedConversation
import com.relay.sms.sync.SyncedMessage
import com.relay.sms.sync.SyncedNote
import com.relay.sms.sync.SyncedNoteMessage
import com.relay.sms.sync.parseChatColorArgb
import com.relay.sms.ui.theme.BubbleGradient

/**
 * Client mode — wire → mirror mapping. Pure functions, unit-tested.
 *
 * The wire carries ids as decimal strings and enums as lowercase
 * names; the data module only ever sees parsed values (Long ids,
 * domain enums), so the mirror never has to guess. A row whose id
 * does not parse is dropped (null) — a malformed id can never be
 * the upsert key, and the engine logs the drop. An attachment whose
 * id does not parse is dropped on its own — one bad attachment must
 * not lose its message.
 *
 * Enum fallbacks never throw: an unknown type reads as SMS, an
 * unknown direction as incoming, and an unknown status as
 * RECEIVED for an incoming message / SENT for an outgoing one
 * (the states a message in that direction has necessarily passed).
 */

/** Parses a wire id (a decimal string) or null when it is not a number. */
fun parseHubId(raw: String): Long? = raw.toLongOrNull()

/** `"mms"` → MMS, anything else (incl. unknown) → SMS. */
fun parseMessageType(wire: String): MessageType =
    if (wire == "mms") MessageType.MMS else MessageType.SMS

/** `"outgoing"` → OUTGOING, anything else (incl. unknown) → INCOMING. */
fun parseMessageDirection(wire: String): MessageDirection =
    if (wire == "outgoing") MessageDirection.OUTGOING else MessageDirection.INCOMING

/**
 * The wire status name → [MessageStatus]. Unknown names fall back
 * to the state the direction implies (RECEIVED incoming, SENT
 * outgoing) — a message in that direction has necessarily passed
 * it, so the bubble never shows a wrong state for long.
 */
fun parseMessageStatus(wire: String, direction: MessageDirection): MessageStatus = when (wire) {
    "pending" -> MessageStatus.PENDING
    "sent" -> MessageStatus.SENT
    "delivered" -> MessageStatus.DELIVERED
    "failed" -> MessageStatus.FAILED
    "received" -> MessageStatus.RECEIVED
    "scheduled" -> MessageStatus.SCHEDULED
    else -> if (direction == MessageDirection.INCOMING) {
        MessageStatus.RECEIVED
    } else {
        MessageStatus.SENT
    }
}

/** Wire attachment metadata → mirror data, or null when its id does not parse. */
fun SyncedAttachment.toData(): SyncedAttachmentData? {
    val hubId = parseHubId(id) ?: return null
    return SyncedAttachmentData(
        hubAttachmentId = hubId,
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        durationMs = durationMs,
        thumbBase64 = thumbBase64,
    )
}

/** Wire message → mirror data, or null when its id or conversation id does not parse. */
fun SyncedMessage.toData(): SyncedMessageData? {
    val hubId = parseHubId(id) ?: return null
    val hubConvId = parseHubId(conversationId) ?: return null
    val direction = parseMessageDirection(direction)
    return SyncedMessageData(
        hubMessageId = hubId,
        hubConversationId = hubConvId,
        address = address,
        body = body,
        type = parseMessageType(type),
        direction = direction,
        date = date,
        dateSent = dateSent,
        read = read,
        starred = starred,
        // Older hub may sync FAILED + read_at (watchdog flip after
        // the read stamp): read proof wins, terminal status is
        // DELIVERED with no error, matching the phone.
        status = if (direction == MessageDirection.OUTGOING && readAt != null) {
            MessageStatus.DELIVERED
        } else {
            parseMessageStatus(status, direction)
        },
        errorCode = if (direction == MessageDirection.OUTGOING && readAt != null) {
            null
        } else {
            errorCode
        },
        replyToHubMessageId = replyToMessageId?.let(::parseHubId),
        // Item 7 — the quote snapshot rides the frame like the
        // reply id, verbatim (plain text, no id to parse).
        replyQuoteSender = replyQuoteSender,
        replyQuoteText = replyQuoteText,
        reaction = reaction,
        reactionByAddress = reactionBy,
        reactionIsOwn = reactionIsOwn,
        clientMessageId = clientMessageId,
        attachments = attachments.mapNotNull { it.toData() },
        encrypted = encrypted,
        decryptFailed = decryptFailed,
        readAt = readAt,
        // E2E edit/delete — the stable E2E identity + edited
        // markers ride the frame verbatim (an older hub omits
        // them; the defaults read as never-edited plain).
        e2eMessageId = e2eMessageId,
        editedAt = editedAt,
        editRevision = editRevision,
        viaDirect = viaDirect,
    )
}

/** Wire conversation → mirror data, or null when its id does not parse. */
fun SyncedConversation.toData(): SyncedConversationData? {
    val hubId = parseHubId(id) ?: return null
    return SyncedConversationData(
        hubConversationId = hubId,
        title = title,
        displayName = displayName,
        customName = customName,
        addresses = addresses,
        lastMessagePreview = lastMessagePreview,
        lastMessageAt = lastMessageAt,
        unreadCount = unread,
        pinned = pinned,
        muted = muted,
        archived = archived,
        isBlocked = blocked,
        pinnedMessageHubId = pinnedMessageId?.let(::parseHubId),
        pinnedMessageAt = pinnedMessageAt,
        encrypted = encrypted,
        // Round 62 — the hub's per-chat accent, parsed to the ARGB
        // the mirror row stores. An invalid wire value parses to
        // null (default accent) rather than failing the whole row:
        // a corrupt color must never drop the conversation.
        bubbleColorArgb = chatColor?.parseChatColorArgb(),
        // Round 71 item 14 — the gradient preset id rides the same
        // way: a known id lands on the mirror row, an unknown one
        // parses to null (no gradient) rather than failing the row
        // — a corrupt gradient must never drop the conversation.
        // The hub never sends both a colour and a gradient (they
        // are mutually exclusive on the row), so no precedence
        // rule is needed here.
        bubbleGradientId = chatGradient?.takeIf { BubbleGradient.isKnownId(it) },
        groupLeftAt = groupLeftAt,
        groupBlockedAt = groupBlockedAt,
        // Disappearing messages — the hub's timer rides the
        // frame (`0` / absent from an older hub = off); a
        // non-positive wire value reads as off rather than
        // dropping the row, like a corrupt colour.
        disappearingTimerMs = disappearingTimerMs.takeIf { it > 0L },
        // Vault conversation sync — the hub's placement
        // mirrors onto the local row, so this device's Vault
        // screen lists the conversation behind the synced
        // PIN and the main list / search / scheduled masking
        // / notification gates treat it like a locally
        // vaulted conversation. Absent from an older hub
        // reads false.
        inVault = inVault,
    )
}

/**
 * Round 36 phase 2 — wire note → mirror data, or null when its id
 * does not parse. The wire's `message_count` is dropped: the mobile
 * mirror shows the preview, never a count (the desktop uses it).
 */
fun SyncedNote.toData(): SyncedNoteData? {
    val hubId = parseHubId(id) ?: return null
    return SyncedNoteData(
        hubNoteId = hubId,
        title = title,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastMessageAt = lastMessageAt,
        lastMessagePreview = lastMessagePreview,
        pinned = pinned,
        archived = archived,
        pinnedMessageHubId = pinnedMessageId?.let(::parseHubId),
        pinnedMessageAt = pinnedMessageAt,
        inVault = inVault,
        category = com.relay.sms.domain.categories.MessageCategory.fromWireKey(category),
        customCategoryId = customCategoryId?.let(::parseHubId),
    )
}

/** Round 36 phase 2 — wire note attachment metadata → mirror data, or null when its id does not parse. */
fun SyncedAttachment.toNoteData(): SyncedNoteAttachmentData? {
    val hubId = parseHubId(id) ?: return null
    return SyncedNoteAttachmentData(
        hubAttachmentId = hubId,
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        durationMs = durationMs,
    )
}

/** Round 36 phase 2 — wire note entry → mirror data, or null when its id or note id does not parse. */
fun SyncedNoteMessage.toData(): SyncedNoteMessageData? {
    val hubId = parseHubId(id) ?: return null
    val hubNoteId = parseHubId(noteId) ?: return null
    return SyncedNoteMessageData(
        hubMessageId = hubId,
        hubNoteId = hubNoteId,
        body = body,
        date = date,
        edited = edited,
        clientMessageId = clientMessageId,
        attachments = attachments.mapNotNull { it.toNoteData() },
        // Round 71 item 18 — the quoted target's hub id; an
        // unparseable id drops the quote (the entry still
        // syncs), never the row.
        replyToHubMessageId = replyToMessageId?.let(::parseHubId),
    )
}
