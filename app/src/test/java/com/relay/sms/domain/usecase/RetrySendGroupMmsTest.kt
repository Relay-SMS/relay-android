/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.SendErrorCode
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.OutgoingMessageMirror
import com.relay.sms.domain.sender.SmsSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * A failed group-MMS text bubble ("Not sent" + "Retry sending" in the group
 * thread) retries as one MMS to the members. The group echo copy — same
 * `a;b` address, never dispatched — stays refused.
 */
class RetrySendGroupMmsTest {

    private val repo = mockk<ConversationRepository>()
    private val sender = mockk<SmsSender>()
    private val mirror = mockk<OutgoingMessageMirror>()
    private val blocked = mockk<BlockedNumberRepository>()
    private val mms = mockk<MmsDispatcher>()

    private fun useCase() = RetrySendUseCase(
        repo,
        sender,
        mirror,
        blocked,
        mmsDispatcher = mms,
    )

    private fun groupRow(
        type: Message.Type,
        attachmentsCount: Int,
        mmsSystemId: Long?,
    ) = Message(
        id = 7L,
        conversationId = 1L,
        address = "0617332729;0607231541",
        body = "Test groupe",
        type = type,
        direction = Message.Direction.OUTGOING,
        date = 0L,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.FAILED,
        errorCode = SendErrorCode.AMBIGUOUS_MMS_FAILURE,
        attachmentsCount = attachmentsCount,
        subId = null,
        scheduledAt = null,
        mmsSystemId = mmsSystemId,
    )

    @Test
    fun `a failed group MMS text re-dispatches one MMS to every member`() = runTest {
        coEvery { repo.findMessageForResend(7L) } returns
            groupRow(Message.Type.MMS, attachmentsCount = 0, mmsSystemId = 99L)
        coEvery { repo.findAttachmentsForMessage(7L) } returns emptyList()
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(7L) } returns 1
        coEvery {
            mms.sendMediaMms(
                7L,
                listOf("0617332729", "0607231541"),
                emptyList(),
                "Test groupe",
                null,
                false,
            )
        } returns Outcome.Success(Unit)

        val issue = useCase().invoke(7L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
        coVerify(exactly = 1) {
            mms.sendMediaMms(
                7L,
                listOf("0617332729", "0607231541"),
                emptyList(),
                "Test groupe",
                null,
                false,
            )
        }
    }

    @Test
    fun `a blocked member is excluded from the group retry`() = runTest {
        coEvery { repo.findMessageForResend(7L) } returns
            groupRow(Message.Type.MMS, attachmentsCount = 0, mmsSystemId = 99L)
        coEvery { repo.findAttachmentsForMessage(7L) } returns emptyList()
        coEvery { blocked.isBlocked("0617332729") } returns false
        coEvery { blocked.isBlocked("0607231541") } returns true
        coEvery { mirror.resetOutgoingForRetry(7L) } returns 1
        coEvery {
            mms.sendMediaMms(7L, listOf("0617332729"), emptyList(), "Test groupe", null, false)
        } returns Outcome.Success(Unit)

        val issue = useCase().invoke(7L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
    }

    @Test
    fun `the group media echo stays refused`() = runTest {
        // Echo of group media: type MMS with attachments, no system row.
        coEvery { repo.findMessageForResend(7L) } returns
            groupRow(Message.Type.MMS, attachmentsCount = 1, mmsSystemId = null)
        coEvery { blocked.isBlocked(any()) } returns false

        val issue = useCase().invoke(7L)

        assertThat(issue).isEqualTo(Outcome.Failure(AppError.GroupEchoRetryUnsupported))
        coVerify(exactly = 0) { mirror.resetOutgoingForRetry(any()) }
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
    }
}
