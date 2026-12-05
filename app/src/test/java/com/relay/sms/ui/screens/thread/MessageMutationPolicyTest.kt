/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the menu eligibility: only the user's own
 * SENT/DELIVERED encrypted text carrying its E2E identity may
 * be edited or deleted for everyone. Received, plain, media,
 * pending/failed, and legacy (unidentified) messages never are.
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
    )

    @Test fun `own delivered encrypted identified text is eligible`() {
        assertThat(message().isE2eMutationEligible()).isTrue()
        assertThat(message(status = Message.Status.SENT).isE2eMutationEligible()).isTrue()
    }

    @Test fun `received plain media and legacy messages are not eligible`() {
        assertThat(
            message(direction = Message.Direction.INCOMING).isE2eMutationEligible(),
        ).isFalse()
        assertThat(message(encrypted = false).isE2eMutationEligible()).isFalse()
        assertThat(message(e2eMessageId = null).isE2eMutationEligible()).isFalse()
        assertThat(message(e2eMessageId = " ").isE2eMutationEligible()).isFalse()
        assertThat(message(type = Message.Type.MMS).isE2eMutationEligible()).isFalse()
        assertThat(message(attachmentsCount = 1).isE2eMutationEligible()).isFalse()
        assertThat(message(decryptFailed = true).isE2eMutationEligible()).isFalse()
        assertThat(message(body = " ").isE2eMutationEligible()).isFalse()
    }

    @Test fun `pending failed and scheduled messages are not eligible`() {
        for (status in listOf(
            Message.Status.PENDING,
            Message.Status.FAILED,
            Message.Status.SCHEDULED,
            Message.Status.RECEIVED,
        )) {
            assertThat(message(status = status).isE2eMutationEligible()).isFalse()
        }
    }
}
