/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Edit/delete-for-everyone manager: validation (own, encrypted,
 * identified, text with no attachments, SENT/DELIVERED — media,
 * HD and sticker rows are held), capability re-checked at
 * mutation time, dispatch before local apply, and group fanout
 * of one fragment set with partial failure reported and the
 * local row left untouched.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eMessageMutationManagerTest {

    private companion object {
        const val BOB = "+33612345678"
        const val CAROL = "+33655555555"
        const val OWN = "+33611111111"
        const val E2E_ID = "123e4567-e89b-12d3-a456-426614174000"
    }

    private class Harness(blocked: Set<String> = emptySet()) {
        var row: MessageEntity? = ownRow()
        val messageDao: MessageDao = mockk()
        val sendManager: E2eSendManager = mockk()
        val groupSessions: E2eGroupSessionManager = mockk()
        val applier: E2eMessageMutationApplier = mockk()
        val manager = E2eMessageMutationManager(
            messageDao = messageDao,
            sendManager = sendManager,
            groupSessions = groupSessions,
            applier = applier,
            blockedRepo = FakeBlockedRepo(blocked),
        )

        init {
            coEvery { messageDao.findById(any()) } answers { row }
            coEvery { sendManager.decideSend(any(), any()) } returns
                E2eSendGate.Decision.Encrypted(editDeleteCapable = true)
            coEvery {
                sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
            } returns Outcome.Success(Unit)
            coEvery { groupSessions.decideGroupSend(any(), any()) } returns
                E2eGroupSendGate.Decision.Encrypted(editDeleteCapable = true)
            coEvery {
                groupSessions.encryptGroupMessageBytes(any(), any(), any(), any(), any())
            } returns Outcome.Success(
                E2eGroupSendGate.EncryptedGroupMessage(listOf("frag-1", "frag-2"), "ab".repeat(16)),
            )
            coEvery {
                sendManager.sendGroupMessageMutation(any(), any(), any(), any())
            } returns Outcome.Success(Unit)
            coEvery { groupSessions.ownNumber() } returns OWN
            coEvery {
                applier.applyOwnEdit(any(), any(), any(), any(), any(), any(), any())
            } returns true
            coEvery {
                applier.applyOwnDelete(any(), any(), any(), any(), any(), any())
            } returns true
        }
    }

    @Test
    fun `a 1-1 edit dispatches the mutation then applies locally`() = runTest {
        val harness = Harness()
        val json = slot<ByteArray>()

        val outcome = harness.manager.editMessage(1L, "new text")

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        coVerify(exactly = 1) {
            harness.sendManager.sendMessageMutationBytes(
                BOB,
                capture(json),
                any(),
                null,
                E2ePayloadType.MESSAGE_EDIT,
            )
        }
        val mutation = E2eMessageMutationCodec.decodeMutationBytes(json.captured, isDelete = false)
        assertThat(mutation!!.id).isEqualTo(E2E_ID)
        assertThat(mutation.rev).isEqualTo(1)
        assertThat(mutation.body).isEqualTo("new text")
        coVerify(exactly = 1) {
            harness.applier.applyOwnEdit(1L, any(), E2E_ID, 1, any(), "new text", any())
        }
    }

    @Test
    fun `a 1-1 delete dispatches a bodyless mutation then applies locally`() = runTest {
        val harness = Harness()
        val json = slot<ByteArray>()

        val outcome = harness.manager.deleteForEveryone(1L)

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        coVerify(exactly = 1) {
            harness.sendManager.sendMessageMutationBytes(
                BOB,
                capture(json),
                any(),
                null,
                E2ePayloadType.MESSAGE_DELETE,
            )
        }
        val mutation = E2eMessageMutationCodec.decodeMutationBytes(json.captured, isDelete = true)
        assertThat(mutation!!.id).isEqualTo(E2E_ID)
        assertThat(mutation.body).isNull()
        coVerify(exactly = 1) {
            harness.applier.applyOwnDelete(1L, any(), E2E_ID, 1, any(), any())
        }
    }

    @Test
    fun `a grouped delete dispatches every member then applies one batch`() = runTest {
        val harness = Harness()
        val rows = mapOf(
            1L to ownRow(type = MessageType.MMS, attachmentsCount = 1),
            2L to ownRow(type = MessageType.MMS, attachmentsCount = 1).copy(
                id = 2L,
                e2eMessageId = "123e4567-e89b-12d3-a456-426614174001",
            ),
        )
        coEvery { harness.messageDao.findById(any()) } answers { rows[firstArg()] }
        coEvery { harness.sendManager.decideSend(any(), any()) } returns
            E2eSendGate.Decision.Encrypted(
                editDeleteCapable = true,
                mediaDeleteCapable = true,
            )
        val applied = slot<List<E2eMessageMutationApplier.OwnDelete>>()
        coEvery { harness.applier.applyOwnDeletes(capture(applied), any()) } returns true

        val outcome = harness.manager.deleteManyForEveryone(listOf(1L, 2L))

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        coVerify(exactly = 2) {
            harness.sendManager.sendMessageMutationBytes(
                BOB,
                any(),
                any(),
                null,
                E2ePayloadType.MESSAGE_DELETE,
            )
        }
        // One local batch apply for both members — the stack
        // vanishes whole, never member by member.
        assertThat(applied.captured.map { it.messageId }).containsExactly(1L, 2L).inOrder()
        coVerify(exactly = 0) {
            harness.applier.applyOwnDelete(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `editing to the current body is a no-op success`() = runTest {
        val harness = Harness()

        val outcome = harness.manager.editMessage(1L, "original text")

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        coVerify(exactly = 0) {
            harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a dispatch failure leaves the local row untouched`() = runTest {
        val harness = Harness()
        coEvery {
            harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
        } returns Outcome.Failure(AppError.Telephony("radio refused"))

        val outcome = harness.manager.editMessage(1L, "new text")

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        coVerify(exactly = 0) {
            harness.applier.applyOwnEdit(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a peer without edit-delete capability receives no mutation`() = runTest {
        val harness = Harness()
        coEvery { harness.sendManager.decideSend(any(), any()) } returns
            E2eSendGate.Decision.Encrypted(editDeleteCapable = false)

        val outcome = harness.manager.deleteForEveryone(1L)

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        coVerify(exactly = 0) {
            harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.applier.applyOwnDelete(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a blocked peer receives no mutation`() = runTest {
        val harness = Harness(blocked = setOf(BOB))

        val outcome = harness.manager.editMessage(1L, "new text")

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        coVerify(exactly = 0) {
            harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `blank edits and missing rows are refused`() = runTest {
        val harness = Harness()
        assertThat(harness.manager.editMessage(1L, "  "))
            .isInstanceOf(Outcome.Failure::class.java)
        harness.row = null
        assertThat(harness.manager.deleteForEveryone(99L))
            .isInstanceOf(Outcome.Failure::class.java)
        coVerify(exactly = 0) {
            harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `incoming plain unidentified media and unsent rows are held`() = runTest {
        val rows = listOf(
            ownRow(direction = MessageDirection.INCOMING),
            ownRow(encrypted = false),
            ownRow(e2eMessageId = null),
            ownRow(type = MessageType.MMS, attachmentsCount = 1),
            ownRow(status = MessageStatus.PENDING),
            ownRow(status = MessageStatus.FAILED),
            ownRow(hidden = true),
        )
        for (row in rows) {
            val harness = Harness()
            harness.row = row
            assertThat(harness.manager.editMessage(1L, "new text"))
                .isInstanceOf(Outcome.Failure::class.java)
            assertThat(harness.manager.deleteForEveryone(1L))
                .isInstanceOf(Outcome.Failure::class.java)
            coVerify(exactly = 0) {
                harness.sendManager.sendMessageMutationBytes(any(), any(), any(), any(), any())
            }
        }
    }

    @Test
    fun `a group edit fans the same fragments out to every member`() = runTest {
        val harness = Harness()
        harness.row = ownRow(address = "$BOB;$CAROL")

        val outcome = harness.manager.editMessage(1L, "group edit")

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        coVerify(exactly = 1) {
            harness.groupSessions.encryptGroupMessageBytes(
                listOf(BOB, CAROL),
                any(),
                null,
                any(),
                E2ePayloadType.GROUP_MESSAGE_EDIT,
            )
        }
        coVerify(exactly = 1) {
            harness.sendManager.sendGroupMessageMutation(BOB, listOf("frag-1", "frag-2"), any(), null)
        }
        coVerify(exactly = 1) {
            harness.sendManager.sendGroupMessageMutation(
                CAROL,
                listOf("frag-1", "frag-2"),
                any(),
                null,
            )
        }
        coVerify(exactly = 1) {
            harness.applier.applyOwnEdit(1L, any(), E2E_ID, 1, any(), "group edit", any())
        }
    }

    @Test
    fun `a partial group failure is reported and not applied locally`() = runTest {
        val harness = Harness()
        harness.row = ownRow(address = "$BOB;$CAROL")
        coEvery {
            harness.sendManager.sendGroupMessageMutation(CAROL, any(), any(), any())
        } returns Outcome.Failure(AppError.Telephony("radio refused"))

        val outcome = harness.manager.deleteForEveryone(1L)

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        // Every member was attempted, but the local row never
        // claims a completeness that did not happen.
        coVerify(exactly = 1) {
            harness.sendManager.sendGroupMessageMutation(BOB, any(), any(), any())
        }
        coVerify(exactly = 1) {
            harness.sendManager.sendGroupMessageMutation(CAROL, any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.applier.applyOwnDelete(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `a group with one member not capable receives no mutation`() = runTest {
        val harness = Harness()
        harness.row = ownRow(address = "$BOB;$CAROL")
        coEvery { harness.groupSessions.decideGroupSend(any(), any()) } returns
            E2eGroupSendGate.Decision.Encrypted(editDeleteCapable = false)

        val outcome = harness.manager.editMessage(1L, "group edit")

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        coVerify(exactly = 0) {
            harness.groupSessions.encryptGroupMessageBytes(any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.sendManager.sendGroupMessageMutation(any(), any(), any(), any())
        }
    }
}

private fun ownRow(
    address: String = "+33612345678",
    direction: MessageDirection = MessageDirection.OUTGOING,
    type: MessageType = MessageType.SMS,
    attachmentsCount: Int = 0,
    encrypted: Boolean = true,
    hidden: Boolean = false,
    status: MessageStatus = MessageStatus.SENT,
    e2eMessageId: String? = "123e4567-e89b-12d3-a456-426614174000",
): MessageEntity = MessageEntity(
    id = 1L,
    conversationId = 7L,
    telephonyUri = null,
    address = address,
    body = "original text",
    type = type,
    direction = direction,
    date = 1_800_000_000_000L,
    dateSent = null,
    status = status,
    attachmentsCount = attachmentsCount,
    hidden = hidden,
    encrypted = encrypted,
    e2eMessageId = e2eMessageId,
)
