/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.domain.mms.chunkedTransferMessageId
import com.relay.sms.domain.model.Message

/**
 * E2E edit/delete — whether the thread UI may offer Edit on this
 * message: the user's own SENT/DELIVERED encrypted text carrying
 * its stable E2E identity. Mirrors the mutation manager's edit
 * validation so the menu never offers what the hub would refuse;
 * the manager still re-validates at apply time. Media is never
 * editable.
 */
internal fun Message.isE2eEditEligible(): Boolean =
    isE2eIdentifiedOwn() &&
        type == Message.Type.SMS &&
        attachmentsCount == 0 &&
        attachments.isEmpty() &&
        body.isNotBlank()

/**
 * E2E delete-for-everyone — the user's own SENT/DELIVERED
 * encrypted text OR identified media (image/video/GIF/file/
 * voice, grouped images, one HD/sticker transfer leader). Media
 * qualifies when it carries the stable UUID its key messages
 * carried. A chunked transfer also qualifies unstamped: its
 * shared UUID derives from the transfer id in the chunk wire
 * name, and the mutation manager heals the stamp from that
 * name when the delete lands — media sent before the peer's
 * media-delete declaration arrived no longer strands on
 * Delete for me (Kristin 2026-12-08, E2E sticker). Mirrors
 * the mutation manager's delete validation.
 */
internal fun Message.isE2eDeleteForEveryoneEligible(): Boolean {
    val shapeOk =
        (type == Message.Type.SMS && attachmentsCount == 0 && attachments.isEmpty()) ||
            (type == Message.Type.MMS && (attachmentsCount > 0 || attachments.isNotEmpty()))
    if (!shapeOk || !isE2eOwnSent()) return false
    return !e2eMessageId.isNullOrBlank() ||
        attachments.any { chunkedTransferMessageId(it.fileName) != null }
}

private fun Message.isE2eIdentifiedOwn(): Boolean =
    isE2eOwnSent() && !e2eMessageId.isNullOrBlank()

private fun Message.isE2eOwnSent(): Boolean =
    direction == Message.Direction.OUTGOING &&
        encrypted &&
        !decryptFailed &&
        (status == Message.Status.SENT || status == Message.Status.DELIVERED)
