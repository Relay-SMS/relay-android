/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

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
 * qualifies only when it carries the stable UUID its key
 * messages carried (flags bit 5): media sent before both sides
 * updated has none and keeps Delete for me only. Mirrors the
 * mutation manager's delete validation.
 */
internal fun Message.isE2eDeleteForEveryoneEligible(): Boolean =
    isE2eIdentifiedOwn() &&
        (
            (type == Message.Type.SMS && attachmentsCount == 0 && attachments.isEmpty()) ||
                (type == Message.Type.MMS && (attachmentsCount > 0 || attachments.isNotEmpty()))
            )

private fun Message.isE2eIdentifiedOwn(): Boolean =
    direction == Message.Direction.OUTGOING &&
        encrypted &&
        !decryptFailed &&
        !e2eMessageId.isNullOrBlank() &&
        (status == Message.Status.SENT || status == Message.Status.DELIVERED)
