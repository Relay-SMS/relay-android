/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the menu eligibility: only the user's own
 * SENT/DELIVERED encrypted message carrying its E2E identity
 * may be edited (text only) or deleted for everyone (text or
 * identified media). Received, plain, pending/failed, and
 * legacy (unidentified) messages never are.
 */
class MessageMutationPolicyTest {

    private fun message(
        direction: Message.Direction = Message.Direction.OUTGOING,
        status: Message.Status = Message.Status.DELIVERED,
        encrypted: Boolean = true,
        decryptFailed: Boolean = false,
        type: Message.Type = Message.Type.SMS,
        attachmentsCount: Int = 0,
        body: String = "hello",
        e2eMessageId: String? = "e2e-uuid",
        attachments: List<Attachment> = emptyList(),
    ): Message = Message(
        id = 1L,
        conversationId = 2L,
        address = "+15551234567",
        body = body,
        type = type,
        direction = direction,
        date = 1_700_000_000_000L,
        dateSent = null,
        read = true,
        starred = false,
        status = status,
        errorCode = null,
        attachmentsCount = attachmentsCount,
        subId = null,
        scheduledAt = null,
        encrypted = encrypted,
        decryptFailed = decryptFailed,
        e2eMessageId = e2eMessageId,
        attachments = attachments,
    )

    @Test fun `own delivered encrypted identified text is eligible`() {
        assertThat(message().isE2eEditEligible()).isTrue()
        assertThat(message(status = Message.Status.SENT).isE2eEditEligible()).isTrue()
    }

    @Test fun `received plain media and legacy messages are not eligible`() {
        assertThat(
            message(direction = Message.Direction.INCOMING).isE2eEditEligible(),
        ).isFalse()
        assertThat(message(encrypted = false).isE2eEditEligible()).isFalse()
        assertThat(message(e2eMessageId = null).isE2eEditEligible()).isFalse()
        assertThat(message(e2eMessageId = " ").isE2eEditEligible()).isFalse()
        assertThat(message(type = Message.Type.MMS).isE2eEditEligible()).isFalse()
        assertThat(message(attachmentsCount = 1).isE2eEditEligible()).isFalse()
        assertThat(message(decryptFailed = true).isE2eEditEligible()).isFalse()
        assertThat(message(body = " ").isE2eEditEligible()).isFalse()
    }

    @Test fun `identified media deletes for everyone but never edits`() {
        val media = message(type = Message.Type.MMS, attachmentsCount = 1, body = "")
        assertThat(media.isE2eDeleteForEveryoneEligible()).isTrue()
        assertThat(media.isE2eEditEligible()).isFalse()
        // Legacy media (no UUID — sent before bit 5) stays out.
        assertThat(
            message(
                type = Message.Type.MMS,
                attachmentsCount = 1,
                body = "",
                e2eMessageId = null,
            ).isE2eDeleteForEveryoneEligible(),
        ).isFalse()
        // Received media is never ours to delete for everyone.
        assertThat(
            message(
                direction = Message.Direction.INCOMING,
                type = Message.Type.MMS,
                attachmentsCount = 1,
                body = "",
            ).isE2eDeleteForEveryoneEligible(),
        ).isFalse()
        // Identified text deletes for everyone too.
        assertThat(message().isE2eDeleteForEveryoneEligible()).isTrue()
    }

    @Test fun `unstamped chunked sticker leader deletes for everyone`() {
        // Sent before the peer's media-delete declaration
        // landed: no stamped UUID, but the chunk wire name
        // derives the shared one (Kristin 2026-12-08).
        val chunk = Attachment(
            id = 7L,
            messageId = 1L,
            mimeType = "application/octet-stream",
            fileName =
            "relay-sticker-0123456789abcdef0123456789abcdef-1-of-3.webp.part",
            sizeBytes = 1L,
            localUri = "file:///tmp/chunk.part",
            width = null,
            height = null,
            durationMs = null,
        )
        val sticker = message(
            type = Message.Type.MMS,
            attachmentsCount = 1,
            body = "",
            e2eMessageId = null,
            attachments = listOf(chunk),
        )
        assertThat(sticker.isE2eDeleteForEveryoneEligible()).isTrue()
        assertThat(sticker.isE2eEditEligible()).isFalse()
        assertThat(
            message(
                direction = Message.Direction.INCOMING,
                type = Message.Type.MMS,
                attachmentsCount = 1,
                body = "",
                e2eMessageId = null,
                attachments = listOf(chunk),
            ).isE2eDeleteForEveryoneEligible(),
        ).isFalse()
    }

    @Test fun `pending failed and scheduled messages are not eligible`() {
        for (status in listOf(
            Message.Status.PENDING,
            Message.Status.FAILED,
            Message.Status.SCHEDULED,
            Message.Status.RECEIVED,
        )) {
            assertThat(message(status = status).isE2eEditEligible()).isFalse()
        }
    }
}
