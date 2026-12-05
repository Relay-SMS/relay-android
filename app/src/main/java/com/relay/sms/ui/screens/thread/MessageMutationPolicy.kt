/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.domain.model.Message

/**
 * E2E edit/delete — whether the thread UI may offer Edit /
 * Delete for everyone on this message: the user's own
 * SENT/DELIVERED encrypted text carrying its stable E2E
 * identity. This mirrors the mutation manager's validation
 * (own, encrypted, identified, text with no attachments, SENT
 * or DELIVERED) so the menu never offers what the hub would
 * refuse; the manager still re-validates at apply time (the
 * peer's capability may have lapsed since the menu opened).
 * There is no edit window. Received, plain, media, and legacy
 * (unidentified) messages are never eligible — they keep
 * Delete for me only.
 */
internal fun Message.isE2eMutationEligible(): Boolean =
    direction == Message.Direction.OUTGOING &&
        encrypted &&
        !decryptFailed &&
        type == Message.Type.SMS &&
        attachmentsCount == 0 &&
        attachments.isEmpty() &&
        body.isNotBlank() &&
        !e2eMessageId.isNullOrBlank() &&
        (status == Message.Status.SENT || status == Message.Status.DELIVERED)
